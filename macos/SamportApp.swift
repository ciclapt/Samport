import AudioToolbox
import AVFoundation
import CryptoKit
import Cocoa
import CoreMedia
import Foundation
import UserNotifications
import VideoToolbox

// MARK: - Persistent Rotating Action & Session Logger (~/Library/Logs/Samport/samport.log)

final class SamportLogger {
    static let shared = SamportLogger()
    private let queue = DispatchQueue(label: "com.samport.logger", qos: .utility)
    private let maxFileSize: UInt64 = 5 * 1024 * 1024
    private let formatter: DateFormatter = {
        let df = DateFormatter()
        df.locale = Locale(identifier: "en_US_POSIX")
        df.dateFormat = "yyyy-MM-dd HH:mm:ss.SSS"
        return df
    }()

    var logDirectoryURL: URL {
        let home = FileManager.default.homeDirectoryForCurrentUser
        return home.appendingPathComponent("Library/Logs/Samport", isDirectory: true)
    }

    var logFileURL: URL {
        return logDirectoryURL.appendingPathComponent("samport.log")
    }

    var phoneLogFileURL: URL {
        return logDirectoryURL.appendingPathComponent("samport_phone.log")
    }

    func log(_ category: String, _ message: String) {
        let ts = formatter.string(from: Date())
        let cleanMsg = message.replacingOccurrences(of: "\n", with: " ").replacingOccurrences(of: "\r", with: " ")
        let line = "\(ts) [\(category.uppercased())] \(cleanMsg)\n"
        queue.async { [weak self] in
            guard let self = self else { return }
            let fm = FileManager.default
            let dir = self.logDirectoryURL
            let file = self.logFileURL
            do {
                if !fm.fileExists(atPath: dir.path) {
                    try fm.createDirectory(at: dir, withIntermediateDirectories: true)
                }
                if fm.fileExists(atPath: file.path),
                   let attrs = try? fm.attributesOfItem(atPath: file.path),
                   let size = attrs[.size] as? UInt64,
                   size > self.maxFileSize {
                    let rotated = dir.appendingPathComponent("samport.log.1")
                    try? fm.removeItem(at: rotated)
                    try? fm.moveItem(at: file, to: rotated)
                }
                if let data = line.data(using: .utf8) {
                    if fm.fileExists(atPath: file.path),
                       let handle = try? FileHandle(forWritingTo: file) {
                        defer { try? handle.close() }
                        _ = try? handle.seekToEnd()
                        try? handle.write(contentsOf: data)
                    } else {
                        try data.write(to: file, options: .atomic)
                    }
                }
            } catch {}
        }
    }
}

// MARK: - POSIX Socket Helpers

private func createTCPListener(port: UInt16) -> Int32 {
    let fd = socket(AF_INET, SOCK_STREAM, 0)
    guard fd >= 0 else { return -1 }
    var yes: Int32 = 1
    setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &yes, socklen_t(MemoryLayout<Int32>.size))
    var addr = sockaddr_in()
    addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
    addr.sin_family = sa_family_t(AF_INET)
    addr.sin_port = port.bigEndian
    addr.sin_addr.s_addr = INADDR_ANY.bigEndian
    let bindRes = withUnsafePointer(to: &addr) {
        $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
            bind(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
        }
    }
    if bindRes < 0 || listen(fd, 4) < 0 {
        close(fd)
        return -1
    }
    return fd
}

private func connectTCPSocket(host: String, port: UInt16, timeoutSec: Int = 8) -> Int32 {
    let fd = socket(AF_INET, SOCK_STREAM, 0)
    guard fd >= 0 else { return -1 }
    var tv = timeval(tv_sec: timeoutSec, tv_usec: 0)
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, socklen_t(MemoryLayout<timeval>.size))
    setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, socklen_t(MemoryLayout<timeval>.size))
    var yes: Int32 = 1
    setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &yes, socklen_t(MemoryLayout<Int32>.size))
    setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &yes, socklen_t(MemoryLayout<Int32>.size))

    var addr = sockaddr_in()
    addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
    addr.sin_family = sa_family_t(AF_INET)
    addr.sin_port = port.bigEndian
    inet_pton(AF_INET, host, &addr.sin_addr)

    let res = withUnsafePointer(to: &addr) {
        $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
            connect(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
        }
    }
    if res < 0 {
        close(fd)
        return -1
    }
    return fd
}

private func sendAll(fd: Int32, bytes: [UInt8]) -> Bool {
    guard fd >= 0, !bytes.isEmpty else { return false }
    var sent = 0
    return bytes.withUnsafeBytes { rawBuf in
        guard let base = rawBuf.baseAddress else { return false }
        while sent < bytes.count {
            let n = send(fd, base.advanced(by: sent), bytes.count - sent, 0)
            if n < 0 {
                let err = errno
                if err == EINTR { continue }
                return false
            }
            if n == 0 { return false }
            sent += n
        }
        return true
    }
}

/// Reads exactly `count` bytes from `fd`, tolerating `SO_RCVTIMEO` (`EAGAIN`/`EWOULDBLOCK`) and `EINTR`
/// without dropping the stream when the DeX screen is static.
private func recvExact(fd: Int32, count: Int, isRunning: () -> Bool) -> [UInt8]? {
    var buf = [UInt8](repeating: 0, count: count)
    var got = 0
    while got < count {
        if !isRunning() { return nil }
        let n = buf.withUnsafeMutableBytes { rawBuf -> Int in
            guard let base = rawBuf.baseAddress else { return -1 }
            return recv(fd, base.advanced(by: got), count - got, 0)
        }
        if n > 0 {
            got += n
        } else if n == 0 {
            // Peer closed connection
            return nil
        } else {
            let err = errno
            if err == EINTR || err == EAGAIN || err == EWOULDBLOCK {
                continue
            }
            return nil
        }
    }
    return buf
}

// MARK: - Pairing Key & Daemon Authentication
//
// This Mac keeps a random 32-byte pairing key and installs it on the phone over ADB (already
// authenticated by USB / paired wireless debugging). Over Wi-Fi, every TCP :7240 connection then
// proves knowledge of the key with a challenge-response before sending its normal 4-byte header:
//   client -> "AUTH"; daemon -> "CHAL" + 16 random bytes;
//   client -> HMAC-SHA256(key, "samport-auth-v1" || challenge || "client"); daemon -> "AUOK" / "AUNO".
// USB connections go through `adb forward`, so the phone sees them as loopback and skips this step.

let pairingKeyLength = 32
let phonePairingKeysDir = "/data/local/tmp/samport_keys"
private let daemonAuthContext = Array("samport-auth-v1".utf8)
private let pairingKeyLock = NSLock()
private var pairingKeyCache: [UInt8]?

func pairingKeyFileURL() -> URL {
    let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
        ?? URL(fileURLWithPath: NSHomeDirectory()).appendingPathComponent("Library/Application Support")
    let dir = base.appendingPathComponent("Samport", isDirectory: true)
    try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true,
                                             attributes: [.posixPermissions: 0o700])
    return dir.appendingPathComponent("pairing.key")
}

/// Returns this Mac's pairing key, creating it (mode 0600) on first use.
func loadOrCreatePairingKey() -> [UInt8]? {
    pairingKeyLock.lock()
    defer { pairingKeyLock.unlock() }
    if let cached = pairingKeyCache { return cached }
    let url = pairingKeyFileURL()
    if let data = try? Data(contentsOf: url), data.count == pairingKeyLength {
        pairingKeyCache = [UInt8](data)
        return pairingKeyCache
    }
    // SystemRandomNumberGenerator is a cryptographically secure source on Apple platforms.
    var rng = SystemRandomNumberGenerator()
    let key = (0..<pairingKeyLength).map { _ in UInt8.random(in: .min ... .max, using: &rng) }
    let tmpPath = url.path + ".tmp"
    guard FileManager.default.createFile(atPath: tmpPath, contents: Data(key),
                                         attributes: [.posixPermissions: 0o600]),
          rename(tmpPath, url.path) == 0 else {
        try? FileManager.default.removeItem(atPath: tmpPath)
        return nil
    }
    pairingKeyCache = key
    return key
}

func pairingKeyIdentifier(_ key: [UInt8]) -> String {
    return SHA256.hash(data: Data(key)).map { String(format: "%02x", $0) }.joined().prefix(16).description
}

func isLoopbackHost(_ host: String) -> Bool {
    return host == "127.0.0.1" || host == "localhost" || host == "::1"
}

/// Mutual pairing handshake on a freshly connected daemon socket (see Fold8DeXDaemon.performAuthHandshake).
/// Returns the per-direction AES-256-GCM session keys, or nil.
func authenticateDaemonSocket(fd: Int32) -> (c2s: SymmetricKey, s2c: SymmetricKey)? {
    guard let key = loadOrCreatePairingKey() else { return nil }
    let pk = SymmetricKey(data: key)
    let ctx = Array("samport-auth-v2".utf8)
    let keyId = Array(Array(SHA256.hash(data: Data(key))).prefix(8))
    var rng = SystemRandomNumberGenerator()
    let cNonce = (0..<16).map { _ in UInt8.random(in: .min ... .max, using: &rng) }
    let deadline = Date().addingTimeInterval(5)
    let notExpired = { Date() < deadline }
    guard sendAll(fd: fd, bytes: Array("AUT2".utf8) + keyId + cNonce),
          let head = recvExact(fd: fd, count: 4, isRunning: notExpired),
          head == Array("CHAL".utf8),
          let rest = recvExact(fd: fd, count: 16 + 32, isRunning: notExpired) else {
        return nil
    }
    let sNonce = Array(rest[0..<16])
    let serverProof = Array(rest[16..<48])
    // Verify the phone also knows the key, so an impostor on the network cannot pose as the daemon.
    guard HMAC<SHA256>.isValidAuthenticationCode(serverProof, authenticating: ctx + cNonce + sNonce + Array("server".utf8),
                                                 using: pk) else {
        return nil
    }
    let clientProof = Array(HMAC<SHA256>.authenticationCode(for: ctx + cNonce + sNonce + Array("client".utf8), using: pk))
    guard sendAll(fd: fd, bytes: clientProof),
          let verdict = recvExact(fd: fd, count: 4, isRunning: notExpired),
          verdict == Array("AUOK".utf8) else {
        return nil
    }
    let c2s = Array(HMAC<SHA256>.authenticationCode(for: Array("samport-tcp-v1|c2s".utf8) + cNonce + sNonce, using: pk))
    let s2c = Array(HMAC<SHA256>.authenticationCode(for: Array("samport-tcp-v1|s2c".utf8) + cNonce + sNonce, using: pk))
    return (SymmetricKey(data: c2s), SymmetricKey(data: s2c))
}

private let gcmTagLength = 16
private let maxRecordPlaintext = 16384

private func recordNonce(_ counter: UInt64) -> AES.GCM.Nonce? {
    let bytes: [UInt8] = [0, 0, 0, 0] + (0..<8).map { UInt8(truncatingIfNeeded: counter >> (56 - 8 * UInt64($0))) }
    return try? AES.GCM.Nonce(data: bytes)
}

/// Relays between a local socketpair end (handed to the caller) and the network socket, encrypting
/// outgoing bytes into AES-256-GCM records and decrypting incoming ones. Any tampered, reordered or
/// replayed record closes the connection.
private func startEncryptedDaemonRelay(netFD: Int32, localFD: Int32, c2s: SymmetricKey, s2c: SymmetricKey) {
    let t = Thread {
        var sendCounter: UInt64 = 0
        var recvCounter: UInt64 = 0
        var inbox = [UInt8]()
        var buf = [UInt8](repeating: 0, count: 65536)
        defer {
            shutdown(netFD, SHUT_RDWR)
            close(netFD)
            close(localFD)
        }
        relayLoop: while true {
            var fds = [pollfd(fd: localFD, events: Int16(POLLIN), revents: 0),
                       pollfd(fd: netFD, events: Int16(POLLIN), revents: 0)]
            let pr = poll(&fds, 2, -1)
            if pr < 0 {
                if errno == EINTR { continue }
                break
            }
            // Local caller -> phone
            if fds[0].revents != 0 {
                let n = recv(localFD, &buf, maxRecordPlaintext, 0)
                if n <= 0 { break }
                guard let nonce = recordNonce(sendCounter),
                      let box = try? AES.GCM.seal(buf[0..<n], using: c2s, nonce: nonce) else { break }
                sendCounter += 1
                let ct = Array(box.ciphertext) + Array(box.tag)
                let len = UInt32(ct.count)
                let header: [UInt8] = [UInt8(len >> 24 & 0xff), UInt8(len >> 16 & 0xff), UInt8(len >> 8 & 0xff), UInt8(len & 0xff)]
                if !sendAll(fd: netFD, bytes: header + ct) { break }
            }
            // Phone -> local caller
            if fds[1].revents != 0 {
                let n = recv(netFD, &buf, buf.count, 0)
                if n <= 0 { break }
                inbox.append(contentsOf: buf[0..<n])
                while inbox.count >= 4 {
                    let len = Int(inbox[0]) << 24 | Int(inbox[1]) << 16 | Int(inbox[2]) << 8 | Int(inbox[3])
                    if len < gcmTagLength || len > maxRecordPlaintext + gcmTagLength { break relayLoop }
                    if inbox.count < 4 + len { break }
                    let record = Array(inbox[4..<(4 + len)])
                    inbox.removeFirst(4 + len)
                    guard let nonce = recordNonce(recvCounter),
                          let box = try? AES.GCM.SealedBox(nonce: nonce,
                                                           ciphertext: record[0..<(len - gcmTagLength)],
                                                           tag: record[(len - gcmTagLength)...]),
                          let plain = try? AES.GCM.open(box, using: s2c) else {
                        SamportLogger.shared.log("SECURITY", "Encrypted daemon record failed authentication -> closing")
                        break relayLoop
                    }
                    recvCounter += 1
                    if !plain.isEmpty && !sendAll(fd: localFD, bytes: Array(plain)) { break relayLoop }
                }
            }
        }
    }
    t.name = "SamportEncryptedDaemonRelay"
    t.qualityOfService = .userInteractive
    t.start()
}

/// Opens a connection to the phone daemon. Over the USB tunnel (loopback) this is the plain TCP
/// socket. Over the network the connection is mutually authenticated with the pairing key and
/// encrypted: the returned descriptor is a local socketpair end relayed through AES-256-GCM records,
/// so callers keep using send/recv on it as before.
/// `interactiveQoS` marks the network socket for Wi-Fi voice priority (used by the INPT mouse stream).
func connectDaemonSocket(host: String, port: UInt16 = 7240, timeoutSec: Int = 8, interactiveQoS: Bool = false) -> Int32 {
    let fd = connectTCPSocket(host: host, port: port, timeoutSec: timeoutSec)
    guard fd >= 0 else { return -1 }
    if interactiveQoS {
        var svcType: Int32 = Int32(NET_SERVICE_TYPE_VO)
        setsockopt(fd, SOL_SOCKET, SO_NET_SERVICE_TYPE, &svcType, socklen_t(MemoryLayout<Int32>.size))
        var tos: Int32 = 0xB8 // DSCP EF (Wi-Fi WMM AC_VO priority)
        setsockopt(fd, IPPROTO_IP, IP_TOS, &tos, socklen_t(MemoryLayout<Int32>.size))
    }
    if isLoopbackHost(host) { return fd }

    guard let keys = authenticateDaemonSocket(fd: fd) else {
        SamportLogger.shared.log("PAIRING", "Daemon authentication with \(host) failed: phone not paired with this Mac (connect once over USB) or not the real phone")
        close(fd)
        return -1
    }
    var pair: [Int32] = [-1, -1]
    guard socketpair(AF_UNIX, SOCK_STREAM, 0, &pair) == 0 else {
        close(fd)
        return -1
    }
    var yes: Int32 = 1
    var tv = timeval(tv_sec: timeoutSec, tv_usec: 0)
    for p in pair {
        setsockopt(p, SOL_SOCKET, SO_NOSIGPIPE, &yes, socklen_t(MemoryLayout<Int32>.size))
    }
    // The caller's end keeps the same timeouts it would have had on the TCP socket.
    setsockopt(pair[0], SOL_SOCKET, SO_RCVTIMEO, &tv, socklen_t(MemoryLayout<timeval>.size))
    setsockopt(pair[0], SOL_SOCKET, SO_SNDTIMEO, &tv, socklen_t(MemoryLayout<timeval>.size))
    // The relay waits with poll(); its sockets must not time out on their own.
    var noTimeout = timeval(tv_sec: 0, tv_usec: 0)
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &noTimeout, socklen_t(MemoryLayout<timeval>.size))
    setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &noTimeout, socklen_t(MemoryLayout<timeval>.size))
    startEncryptedDaemonRelay(netFD: fd, localFD: pair[1], c2s: keys.c2s, s2c: keys.s2c)
    return pair[0]
}

// MARK: - Sealed UDP Messages (phone app <-> computer), see SamportCrypto.java
//   "SP1:" + base64(keyId(8) || nonce(12) || AES-256-GCM(ts_ms(8, BE) || utf8 msg) || tag(16))
//   AES key = HMAC-SHA256(pairing key, "samport-udp-v1-enc"); AAD = "samport-udp-v1|" + direction

let udpDirectionToPhone = "to-phone"
let udpDirectionToDesktop = "to-desktop"
private let udpSealPrefix = Array("SP1:".utf8)
private let udpMaxSkewMs: Int64 = 120_000
private let udpNonceLock = NSLock()
private var udpSeenNonces: [Data: TimeInterval] = [:]

enum OpenedUDPMessage {
    case message(String)
    case duplicate   // authentic copy of a message already handled (e.g. unicast + broadcast)
    case invalid
}

private func udpKeyMaterial() -> (encKey: SymmetricKey, keyId: [UInt8])? {
    guard let key = loadOrCreatePairingKey() else { return nil }
    let enc = HMAC<SHA256>.authenticationCode(for: Array("samport-udp-v1-enc".utf8), using: SymmetricKey(data: key))
    let keyId = Array(Array(SHA256.hash(data: Data(key))).prefix(8))
    return (SymmetricKey(data: Array(enc)), keyId)
}

func sealUDPMessage(_ message: String, direction: String = udpDirectionToPhone) -> [UInt8]? {
    guard let km = udpKeyMaterial() else { return nil }
    let ts = UInt64(bitPattern: Int64(Date().timeIntervalSince1970 * 1000))
    var plain = (0..<8).map { UInt8(truncatingIfNeeded: ts >> (56 - 8 * $0)) }
    plain.append(contentsOf: Array(message.utf8))
    do {
        let nonce = AES.GCM.Nonce()
        let box = try AES.GCM.seal(plain, using: km.encKey, nonce: nonce,
                                   authenticating: Array("samport-udp-v1|\(direction)".utf8))
        let raw = km.keyId + Array(nonce) + Array(box.ciphertext) + Array(box.tag)
        return udpSealPrefix + Array(Data(raw).base64EncodedString().utf8)
    } catch {
        return nil
    }
}

func openUDPMessage(_ bytes: [UInt8], direction: String = udpDirectionToDesktop) -> OpenedUDPMessage {
    var data = bytes
    while let last = data.last, last == 0x0a || last == 0x0d || last == 0x20 { data.removeLast() }
    guard data.count > udpSealPrefix.count, Array(data[0..<udpSealPrefix.count]) == udpSealPrefix,
          let b64 = String(bytes: data[udpSealPrefix.count...], encoding: .utf8),
          let raw = Data(base64Encoded: b64).map({ [UInt8]($0) }),
          raw.count >= 8 + 12 + 16 + 8,
          let km = udpKeyMaterial(),
          Array(raw[0..<8]) == km.keyId else {
        return .invalid
    }
    let nonceBytes = Array(raw[8..<20])
    let plain: [UInt8]
    do {
        let box = try AES.GCM.SealedBox(nonce: AES.GCM.Nonce(data: nonceBytes),
                                        ciphertext: raw[20..<(raw.count - 16)],
                                        tag: raw[(raw.count - 16)...])
        plain = Array(try AES.GCM.open(box, using: km.encKey,
                                       authenticating: Array("samport-udp-v1|\(direction)".utf8)))
    } catch {
        return .invalid
    }
    let ts = Int64(bitPattern: plain[0..<8].reduce(UInt64(0)) { ($0 << 8) | UInt64($1) })
    let now = Date().timeIntervalSince1970
    guard abs(Int64(now * 1000) - ts) <= udpMaxSkewMs else { return .invalid }

    udpNonceLock.lock()
    defer { udpNonceLock.unlock() }
    udpSeenNonces = udpSeenNonces.filter { $0.value >= now }
    let nonceKey = Data(nonceBytes)
    if udpSeenNonces[nonceKey] != nil { return .duplicate }
    if udpSeenNonces.count > 4096 { return .invalid }
    udpSeenNonces[nonceKey] = now + Double(2 * udpMaxSkewMs) / 1000
    return .message(String(decoding: plain[8...], as: UTF8.self))
}

/// Opens a sealed reply from the phone app, returning the trimmed message or nil.
func openUDPReply(_ bytes: [UInt8]) -> String? {
    if case .message(let m) = openUDPMessage(bytes, direction: udpDirectionToDesktop) {
        return m.trimmingCharacters(in: .whitespacesAndNewlines)
    }
    return nil
}

// MARK: - Low-Latency CoreAudio LPCM 48kHz 16-bit Big-Endian Stereo Player (PID 0x1100)

final class LPCMAudioPlayer {
    private var audioQueue: AudioQueueRef?
    private let lock = NSLock()
    private var freeBuffers = [AudioQueueBufferRef]()
    private var inFlightBuffers: Int = 0
    private var isStarted = false
    private let bufferCount = 48
    private let bufferByteSize: UInt32 = 4096
    var isMuted: Bool = false

    init() {
        setupQueue()
    }

    deinit {
        stop()
    }

    private func setupQueue() {
        var fmt = AudioStreamBasicDescription(
            mSampleRate: 48000.0,
            mFormatID: kAudioFormatLinearPCM,
            mFormatFlags: kLinearPCMFormatFlagIsSignedInteger | kLinearPCMFormatFlagIsBigEndian | kLinearPCMFormatFlagIsPacked,
            mBytesPerPacket: 4,
            mFramesPerPacket: 1,
            mBytesPerFrame: 4,
            mChannelsPerFrame: 2,
            mBitsPerChannel: 16,
            mReserved: 0
        )

        let selfPtr = Unmanaged.passUnretained(self).toOpaque()
        var q: AudioQueueRef?
        let status = AudioQueueNewOutput(
            &fmt,
            { userData, queue, buffer in
                guard let userData = userData else { return }
                let player = Unmanaged<LPCMAudioPlayer>.fromOpaque(userData).takeUnretainedValue()
                player.recycleBuffer(buffer)
            },
            selfPtr,
            nil,
            nil,
            0,
            &q
        )
        guard status == noErr, let validQueue = q else { return }
        AudioQueueSetParameter(validQueue, kAudioQueueParam_Volume, 1.0)
        self.audioQueue = validQueue

        lock.lock()
        for _ in 0..<bufferCount {
            var buf: AudioQueueBufferRef?
            if AudioQueueAllocateBuffer(validQueue, bufferByteSize, &buf) == noErr, let b = buf {
                freeBuffers.append(b)
            }
        }
        lock.unlock()
    }

    private func recycleBuffer(_ buffer: AudioQueueBufferRef) {
        lock.lock()
        if inFlightBuffers > 0 {
            inFlightBuffers -= 1
        }
        if inFlightBuffers == 0 {
            isStarted = false
        }
        if freeBuffers.count < bufferCount {
            freeBuffers.append(buffer)
        }
        lock.unlock()
    }

    func enqueueLPCM(_ pcmBytes: [UInt8]) {
        guard !isMuted, pcmBytes.count >= 4, let q = audioQueue else { return }

        var offset = 0
        let end = (pcmBytes.count / 4) * 4

        while offset < end {
            let chunkLen = min(Int(bufferByteSize), end - offset)
            lock.lock()
            let bufOpt = freeBuffers.isEmpty ? nil : freeBuffers.removeFirst()
            lock.unlock()

            guard let buf = bufOpt else {
                // Drop excess audio packet rather than building latency if queue is full
                break
            }

            pcmBytes.withUnsafeBytes { raw in
                if let src = raw.baseAddress {
                    memcpy(buf.pointee.mAudioData, src.advanced(by: offset), chunkLen)
                }
            }
            buf.pointee.mAudioDataByteSize = UInt32(chunkLen)
            let err = AudioQueueEnqueueBuffer(q, buf, 0, nil)
            if err != noErr {
                lock.lock()
                if freeBuffers.count < bufferCount {
                    freeBuffers.append(buf)
                }
                lock.unlock()
                break
            }

            var shouldStart = false
            lock.lock()
            inFlightBuffers += 1
            if !isStarted && inFlightBuffers >= 2 {
                isStarted = true
                shouldStart = true
            }
            lock.unlock()

            if shouldStart {
                AudioQueueStart(q, nil)
            }
            offset += chunkLen
        }
    }

    func stop() {
        guard let q = audioQueue else { return }
        audioQueue = nil
        lock.lock()
        isStarted = false
        inFlightBuffers = 0
        lock.unlock()
        AudioQueueStop(q, true)
        AudioQueueDispose(q, true)
        lock.lock()
        freeBuffers.removeAll()
        lock.unlock()
    }
}

// MARK: - WFD UIBC Client (Touch / Mouse / Scroll / Keyboard)

final class UIBCClient {
    private var fd: Int32 = -1
    private var lastHost: String = ""
    private var lastPort: UInt16 = 0
    private var lastReconnectAttempt: TimeInterval = 0
    private var isClosed = true
    private let queue = DispatchQueue(label: "com.fold8.dex.uibc", qos: .userInteractive)
    private let moveLock = NSLock()
    private var pendingMove: (pointerId: UInt8, x: Int, y: Int)?
    private var moveDrainScheduled = false
    var streamWidth: Int = 1920
    var streamHeight: Int = 1080

    func connect(host: String, port: UInt16) -> Bool {
        closeSocket()
        self.lastHost = host
        self.lastPort = port
        self.isClosed = false
        for attempt in 0..<3 {
            let sock = connectTCPSocket(host: host, port: port, timeoutSec: 3)
            if sock >= 0 {
                var svcType: Int32 = Int32(NET_SERVICE_TYPE_VO)
                setsockopt(sock, SOL_SOCKET, SO_NET_SERVICE_TYPE, &svcType, socklen_t(MemoryLayout<Int32>.size))
                var tos: Int32 = 0xB8 // DSCP EF (Wi-Fi WMM AC_VO highest interactive priority)
                setsockopt(sock, IPPROTO_IP, IP_TOS, &tos, socklen_t(MemoryLayout<Int32>.size))
                self.fd = sock
                sendHIDKeyboardInit()
                return true
            }
            if attempt < 2 { Thread.sleep(forTimeInterval: 0.2) }
        }
        SamportLogger.shared.log("UIBC", "Failed connecting to UIBC \(host):\(port) after 3 attempts")
        return false
    }

    private func sendPacketOrReconnect(_ pkt: [UInt8], label: String) {
        if fd < 0 && !isClosed && !lastHost.isEmpty && lastPort > 0 {
            let now = ProcessInfo.processInfo.systemUptime
            if now - lastReconnectAttempt >= 1.0 {
                lastReconnectAttempt = now
                let sock = connectTCPSocket(host: lastHost, port: lastPort, timeoutSec: 1)
                if sock >= 0 {
                    var svcType: Int32 = Int32(NET_SERVICE_TYPE_VO)
                    setsockopt(sock, SOL_SOCKET, SO_NET_SERVICE_TYPE, &svcType, socklen_t(MemoryLayout<Int32>.size))
                    var tos: Int32 = 0xB8
                    setsockopt(sock, IPPROTO_IP, IP_TOS, &tos, socklen_t(MemoryLayout<Int32>.size))
                    self.fd = sock
                    SamportLogger.shared.log("UIBC", "Reconnected UIBC socket to \(lastHost):\(lastPort)")
                }
            }
        }
        guard fd >= 0 else { return }
        if !sendAll(fd: fd, bytes: pkt) {
            SamportLogger.shared.log("UIBC", "Send failed (\(label)) -> closing dead UIBC socket for reconnect")
            let dead = fd
            fd = -1
            if dead >= 0 { close(dead) }
        }
    }

    func closeSocket() {
        isClosed = true
        moveLock.lock()
        pendingMove = nil
        moveDrainScheduled = false
        moveLock.unlock()
        let old = fd
        fd = -1
        if old >= 0 {
            close(old)
        }
    }

    /// Registers a virtual USB HID hardware keyboard ("DeX keyboard") inside Samsung's libsecuibc.so (/dev/uhid)
    /// by sending an initial 8-byte zeroed USB Boot Keyboard input report (inputCategory = 1 / HIDC).
    /// Combined with touch_keyboard=1 and show_ime_with_hard_keyboard=0, this prevents Samsung HoneyBoard
    /// from waking Display 0 (phone screen) or showing the on-screen soft keyboard when typing on Mac.
    func sendHIDKeyboardInit() {
        let pkt: [UInt8] = [
            0x00, 0x01, 0x00, 18,
            0x01, // inputPath = 1 (USB)
            0x00, // hidType = 0 (Keyboard -> registers "DeX keyboard" with built-in 63-byte descriptor)
            0x00, // usage = 0 (HID Input Report)
            0x00, 0x08, // report length = 8 bytes (modifier, reserved, 6 keycodes)
            0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
            0x00  // even-byte alignment padding
        ]
        queue.asyncAfter(deadline: .now() + 0.15) { [weak self] in
            self?.sendPacketOrReconnect(pkt, label: "HID_INIT")
        }
    }

    private func buildTouchPacket(action: UInt8, pointerId: UInt8, x: Int, y: Int) -> [UInt8] {
        let maxW = max(1, streamWidth - 1)
        let maxH = max(1, streamHeight - 1)
        let cx = UInt16(max(0, min(maxW, x)))
        let cy = UInt16(max(0, min(maxH, y)))
        return [
            0x00, 0x00, 0x00, 14,
            action, 0x00, 6,
            1, pointerId,
            UInt8((cx >> 8) & 0xFF), UInt8(cx & 0xFF),
            UInt8((cy >> 8) & 0xFF), UInt8(cy & 0xFF),
            0x00
        ]
    }

    func sendTouch(action: UInt8, pointerId: UInt8 = 0, x: Int, y: Int) {
        if action != 2 {
            // Cancel any pending stale move before DOWN or UP so clicks/releases are never out-of-order on Wi-Fi
            moveLock.lock()
            pendingMove = nil
            moveLock.unlock()
        }
        let pkt = buildTouchPacket(action: action, pointerId: pointerId, x: x, y: y)
        queue.async { [weak self] in
            self?.sendPacketOrReconnect(pkt, label: "TOUCH_\(action)")
        }
    }

    /// Latest-wins coalesced touch move for physical mouse dragging so Wi-Fi jitter never queues stale drag backlogs.
    func sendTouchMoveCoalesced(pointerId: UInt8 = 0, x: Int, y: Int) {
        moveLock.lock()
        pendingMove = (pointerId, x, y)
        let shouldSchedule = !moveDrainScheduled
        moveDrainScheduled = true
        moveLock.unlock()
        guard shouldSchedule else { return }
        queue.async { [weak self] in
            guard let self = self else { return }
            self.moveLock.lock()
            let item = self.pendingMove
            self.pendingMove = nil
            self.moveDrainScheduled = false
            self.moveLock.unlock()
            if let m = item {
                let pkt = self.buildTouchPacket(action: 2, pointerId: m.pointerId, x: m.x, y: m.y)
                self.sendPacketOrReconnect(pkt, label: "TOUCH_MOVE")
            }
        }
    }

    func sendKey(action: UInt8, key1: UInt16, key2: UInt16 = 0) {
        let pkt: [UInt8] = [
            0x00, 0x00, 0x00, 12,
            action, 0x00, 5,
            0x00,
            UInt8((key1 >> 8) & 0xFF), UInt8(key1 & 0xFF),
            UInt8((key2 >> 8) & 0xFF), UInt8(key2 & 0xFF)
        ]
        queue.async { [weak self] in
            self?.sendPacketOrReconnect(pkt, label: "KEY_\(action)")
        }
    }

    func sendScroll(vertical: Bool, direction: Int, amount: Int) {
        let ieId: UInt8 = vertical ? 6 : 7
        let mag = UInt16(max(1, min(0x1FFF, amount)))
        let dirBit = UInt16((direction & 1) << 13)
        let word = dirBit | mag
        let pkt: [UInt8] = [
            0x00, 0x00, 0x00, 10,
            ieId, 0x00, 2,
            UInt8((word >> 8) & 0xFF), UInt8(word & 0xFF),
            0x00
        ]
        queue.async { [weak self] in
            self?.sendPacketOrReconnect(pkt, label: "SCROLL")
        }
    }
}

// MARK: - Persistent Binary Mouse Hover & Wheel Scroll Stream (TCP :7240 "INPT")

final class DaemonInputClient {
    private var fd: Int32 = -1
    private var targetHost: String = ""
    private var targetPort: UInt16 = 7240
    private var lastReconnectAttempt: TimeInterval = 0
    private var isClosed = true
    private var isConnecting = false
    private let queue = DispatchQueue(label: "com.samport.daemoninput", qos: .userInteractive)
    private let reconnectQueue = DispatchQueue(label: "com.samport.daemoninput.reconnect", qos: .utility)
    private let stateLock = NSLock()
    private var pendingHover: (nx: Float, ny: Float)?
    private var hoverDrainScheduled = false
    private var pendingScroll: (nx: Float, ny: Float, h: Float, v: Float)?
    private var scrollDrainScheduled = false

    func connect(host: String, port: UInt16 = 7240) {
        queue.async { [weak self] in
            guard let self = self else { return }
            self.targetHost = host
            self.targetPort = port
            self.isClosed = false
            self.triggerAsyncReconnectIfNeeded()
        }
    }

    func closeSocket() {
        stateLock.lock()
        pendingHover = nil
        hoverDrainScheduled = false
        pendingScroll = nil
        scrollDrainScheduled = false
        stateLock.unlock()
        queue.async { [weak self] in
            guard let self = self else { return }
            self.isClosed = true
            if self.fd >= 0 {
                shutdown(self.fd, SHUT_RDWR)
                close(self.fd)
                self.fd = -1
            }
        }
    }

    private func triggerAsyncReconnectIfNeeded() {
        if fd >= 0 || isClosed || isConnecting || targetHost.isEmpty { return }
        let now = ProcessInfo.processInfo.systemUptime
        if now - lastReconnectAttempt < 1.5 { return }
        lastReconnectAttempt = now
        isConnecting = true
        let host = targetHost
        let port = targetPort
        reconnectQueue.async { [weak self] in
            let s = connectDaemonSocket(host: host, port: port, timeoutSec: 2, interactiveQoS: true)
            var readySock: Int32 = -1
            if s >= 0 {
                var noDelay: Int32 = 1
                setsockopt(s, IPPROTO_TCP, TCP_NODELAY, &noDelay, socklen_t(MemoryLayout<Int32>.size))
                var noSigPipe: Int32 = 1
                setsockopt(s, SOL_SOCKET, SO_NOSIGPIPE, &noSigPipe, socklen_t(MemoryLayout<Int32>.size))
                var svcType: Int32 = Int32(NET_SERVICE_TYPE_VO)
                setsockopt(s, SOL_SOCKET, SO_NET_SERVICE_TYPE, &svcType, socklen_t(MemoryLayout<Int32>.size))
                var tos: Int32 = 0xB8 // DSCP EF (Wi-Fi WMM AC_VO priority)
                setsockopt(s, IPPROTO_IP, IP_TOS, &tos, socklen_t(MemoryLayout<Int32>.size))
                let magic = Array("INPT".utf8)
                if sendAll(fd: s, bytes: magic) {
                    readySock = s
                } else {
                    close(s)
                }
            }
            self?.queue.async { [weak self] in
                guard let self = self else {
                    if readySock >= 0 { close(readySock) }
                    return
                }
                self.isConnecting = false
                if self.isClosed {
                    if readySock >= 0 { close(readySock) }
                    return
                }
                if readySock >= 0 {
                    if self.fd >= 0 { close(self.fd) }
                    self.fd = readySock
                }
            }
        }
    }

    private func buildPacket(type: UInt8, nx: Float, ny: Float, vx: Float, vy: Float) -> [UInt8] {
        var bytes = [UInt8](repeating: 0, count: 17)
        bytes[0] = type
        let vals: [UInt32] = [nx.bitPattern, ny.bitPattern, vx.bitPattern, vy.bitPattern]
        for (idx, bits) in vals.enumerated() {
            let base = 1 + idx * 4
            bytes[base]     = UInt8((bits >> 24) & 0xFF)
            bytes[base + 1] = UInt8((bits >> 16) & 0xFF)
            bytes[base + 2] = UInt8((bits >> 8) & 0xFF)
            bytes[base + 3] = UInt8(bits & 0xFF)
        }
        return bytes
    }

    private func sendPacketOnQueue(_ pkt: [UInt8]) {
        if fd < 0 {
            // Never block the input queue or buffer stale ticks while reconnecting over Wi-Fi
            triggerAsyncReconnectIfNeeded()
            return
        }
        if !sendAll(fd: fd, bytes: pkt) {
            close(fd)
            fd = -1
            triggerAsyncReconnectIfNeeded()
        }
    }

    func cancelPendingHover() {
        stateLock.lock()
        pendingHover = nil
        stateLock.unlock()
    }

    private var lastActivityPokeSent: TimeInterval = 0

    func sendUserActivityPokeThrottled() {
        let now = ProcessInfo.processInfo.systemUptime
        guard now - lastActivityPokeSent >= 8.0 else { return }
        lastActivityPokeSent = now
        queue.async { [weak self] in
            guard let self = self else { return }
            self.sendPacketOnQueue(self.buildPacket(type: 4, nx: 0, ny: 0, vx: 0, vy: 0))
        }
    }

    func sendHover(nx: Float, ny: Float) {
        stateLock.lock()
        pendingHover = (nx, ny)
        let shouldSchedule = !hoverDrainScheduled
        hoverDrainScheduled = true
        stateLock.unlock()
        guard shouldSchedule else { return }
        queue.async { [weak self] in
            guard let self = self else { return }
            self.stateLock.lock()
            let item = self.pendingHover
            self.pendingHover = nil
            self.hoverDrainScheduled = false
            self.stateLock.unlock()
            if let p = item {
                self.sendPacketOnQueue(self.buildPacket(type: 1, nx: p.nx, ny: p.ny, vx: 0, vy: 0))
            }
        }
    }

    func sendScroll(nx: Float, ny: Float, hscroll: Float, vscroll: Float) {
        // Coalesce accumulated wheel deltas if a Wi-Fi send is currently in flight so jitter never causes scroll bursts
        stateLock.lock()
        if let cur = pendingScroll {
            let nh = max(-4.5, min(4.5, cur.h + hscroll))
            let nv = max(-4.5, min(4.5, cur.v + vscroll))
            pendingScroll = (nx, ny, nh, nv)
        } else {
            pendingScroll = (nx, ny, hscroll, vscroll)
        }
        let shouldSchedule = !scrollDrainScheduled
        scrollDrainScheduled = true
        stateLock.unlock()
        guard shouldSchedule else { return }
        queue.async { [weak self] in
            guard let self = self else { return }
            self.stateLock.lock()
            let item = self.pendingScroll
            self.pendingScroll = nil
            self.scrollDrainScheduled = false
            self.stateLock.unlock()
            if let s = item {
                self.sendPacketOnQueue(self.buildPacket(type: 2, nx: s.nx, ny: s.ny, vx: s.h, vy: s.v))
            }
        }
    }

    func sendRightClick(nx: Float, ny: Float) {
        cancelPendingHover()
        let pkt = buildPacket(type: 3, nx: nx, ny: ny, vx: 0, vy: 0)
        queue.async { [weak self] in
            self?.sendPacketOnQueue(pkt)
        }
    }
}

// MARK: - MPEG-TS Demuxer (Video PID 0x1011 H.264 + Audio PID 0x1100 LPCM)

final class WFDTSStreamDemuxer {
    private weak var displayLayer: AVSampleBufferDisplayLayer?
    let audioPlayer = LPCMAudioPlayer()
    var onVideoDimensionsChanged: ((Int, Int) -> Void)?
    private var videoPESBuffer = [UInt8]()
    private var audioPESBuffer = [UInt8]()
    private var sps: [UInt8]?
    private var pps: [UInt8]?
    private var formatDesc: CMVideoFormatDescription?
    private(set) var streamWidth: Int = 1920
    private(set) var streamHeight: Int = 1080
    private(set) var decodedFrames: Int = 0
    private(set) var decodedAudioPackets: Int = 0
    private(set) var totalBytes: Int = 0

    init(displayLayer: AVSampleBufferDisplayLayer) {
        self.displayLayer = displayLayer
    }

    func stop() {
        audioPlayer.stop()
    }

    func feedRTPPayload(_ tsBytes: ArraySlice<UInt8>) {
        totalBytes += tsBytes.count
        var idx = tsBytes.startIndex
        while idx < tsBytes.endIndex && tsBytes[idx] != 0x47 {
            idx += 1
        }
        while idx + 188 <= tsBytes.endIndex {
            if tsBytes[idx] != 0x47 {
                idx += 1
                continue
            }
            let b1 = tsBytes[idx + 1]
            let b2 = tsBytes[idx + 2]
            let b3 = tsBytes[idx + 3]
            let pusi = (b1 & 0x40) != 0
            let pid = (Int(b1 & 0x1F) << 8) | Int(b2)
            let afc = (Int(b3) >> 4) & 0x03

            if (afc & 0x01) != 0 {
                var payloadOffset = 4
                if (afc & 0x02) != 0 {
                    let adaptLen = Int(tsBytes[idx + 4])
                    payloadOffset = 5 + adaptLen
                }
                if payloadOffset < 188 {
                    let payload = tsBytes[(idx + payloadOffset)..<(idx + 188)]
                    if pid == 0x1011 {
                        if pusi {
                            if !videoPESBuffer.isEmpty {
                                processVideoPES(videoPESBuffer)
                                videoPESBuffer.removeAll(keepingCapacity: true)
                            }
                            videoPESBuffer.append(contentsOf: payload)
                        } else if !videoPESBuffer.isEmpty {
                            videoPESBuffer.append(contentsOf: payload)
                        }
                        // Zero-Delay PES Flush: Samsung's TSPacketizer writes exact 16-bit PES_packet_length
                        // at bytes [4..5] for frames < 64KB and pads the last TS packet of each frame.
                        // Flushing immediately here eliminates 16.7-33.3ms of frame latency and prevents
                        // the final frame of scrolls/animations from stalling until the next frame arrives.
                        if videoPESBuffer.count >= 6 {
                            let pesPayloadLen = (Int(videoPESBuffer[4]) << 8) | Int(videoPESBuffer[5])
                            if pesPayloadLen > 0 && videoPESBuffer.count >= 6 + pesPayloadLen {
                                processVideoPES(videoPESBuffer)
                                videoPESBuffer.removeAll(keepingCapacity: true)
                            }
                        }
                    } else if pid == 0x1100 {
                        if pusi {
                            if !audioPESBuffer.isEmpty {
                                processAudioPES(audioPESBuffer)
                                audioPESBuffer.removeAll(keepingCapacity: true)
                            }
                            audioPESBuffer.append(contentsOf: payload)
                        } else if !audioPESBuffer.isEmpty {
                            audioPESBuffer.append(contentsOf: payload)
                        }
                        if audioPESBuffer.count >= 6 {
                            let pesPayloadLen = (Int(audioPESBuffer[4]) << 8) | Int(audioPESBuffer[5])
                            if pesPayloadLen > 0 && audioPESBuffer.count >= 6 + pesPayloadLen {
                                processAudioPES(audioPESBuffer)
                                audioPESBuffer.removeAll(keepingCapacity: true)
                            }
                        }
                    }
                }
            }
            idx += 188
        }
    }

    private func processAudioPES(_ pes: [UInt8]) {
        guard pes.count > 14 else { return }
        guard pes[0] == 0x00 && pes[1] == 0x00 && pes[2] == 0x01 else { return }
        let pesPayloadLen = (Int(pes[4]) << 8) | Int(pes[5])
        let pesEnd = (pesPayloadLen > 0) ? min(pes.count, 6 + pesPayloadLen) : pes.count
        let pesHdrLen = Int(pes[8])
        // After 9-byte fixed PES header + pesHdrLen comes the 4-byte WFD LPCM sub-header (0xA0 0x06 0x00 0x11)
        let pcmStart = 9 + pesHdrLen + 4
        guard pcmStart + 4 <= pesEnd else { return }
        let alignedCount = ((pesEnd - pcmStart) / 4) * 4
        guard alignedCount > 0 else { return }
        decodedAudioPackets += 1
        audioPlayer.enqueueLPCM(Array(pes[pcmStart..<(pcmStart + alignedCount)]))
    }

    private func processVideoPES(_ pes: [UInt8]) {
        guard pes.count > 9 else { return }
        var esOffset = 0
        if pes[0] == 0x00 && pes[1] == 0x00 && pes[2] == 0x01 {
            let hdrLen = Int(pes[8])
            esOffset = 9 + hdrLen
        }
        guard esOffset < pes.count else { return }

        var nalRanges = [(start: Int, end: Int)]()
        var i = esOffset
        let end = pes.count
        var currentNALStart: Int?

        while i + 3 <= end {
            if pes[i] == 0x00 && pes[i + 1] == 0x00 {
                if pes[i + 2] == 0x01 {
                    if let s = currentNALStart, i > s {
                        var nalEnd = i
                        if nalEnd > s && pes[nalEnd - 1] == 0x00 {
                            nalEnd -= 1
                        }
                        nalRanges.append((s, nalEnd))
                    }
                    currentNALStart = i + 3
                    i += 3
                    continue
                } else if i + 4 <= end && pes[i + 2] == 0x00 && pes[i + 3] == 0x01 {
                    if let s = currentNALStart, i > s {
                        nalRanges.append((s, i))
                    }
                    currentNALStart = i + 4
                    i += 4
                    continue
                }
            }
            i += 1
        }
        if let s = currentNALStart, s < end {
            nalRanges.append((s, end))
        }

        var vclNALs = [[UInt8]]()
        var formatUpdated = false

        for r in nalRanges where r.end > r.start {
            let nalType = pes[r.start] & 0x1F
            if nalType == 7 {
                let newSPS = Array(pes[r.start..<r.end])
                if sps != newSPS {
                    sps = newSPS
                    formatUpdated = true
                }
            } else if nalType == 8 {
                let newPPS = Array(pes[r.start..<r.end])
                if pps != newPPS {
                    pps = newPPS
                    formatUpdated = true
                }
            } else if nalType == 5 || nalType == 1 {
                vclNALs.append(Array(pes[r.start..<r.end]))
            }
        }

        if (formatUpdated || formatDesc == nil), let spsBytes = sps, let ppsBytes = pps {
            spsBytes.withUnsafeBufferPointer { spsBuf in
                ppsBytes.withUnsafeBufferPointer { ppsBuf in
                    guard let spsPtr = spsBuf.baseAddress, let ppsPtr = ppsBuf.baseAddress else { return }
                    let pointers: [UnsafePointer<UInt8>] = [spsPtr, ppsPtr]
                    let sizes: [Int] = [spsBytes.count, ppsBytes.count]
                    var desc: CMFormatDescription?
                    let status = CMVideoFormatDescriptionCreateFromH264ParameterSets(
                        allocator: kCFAllocatorDefault,
                        parameterSetCount: 2,
                        parameterSetPointers: pointers,
                        parameterSetSizes: sizes,
                        nalUnitHeaderLength: 4,
                        formatDescriptionOut: &desc
                    )
                    if status == noErr, let validDesc = desc {
                        self.formatDesc = validDesc
                        let dims = CMVideoFormatDescriptionGetDimensions(validDesc)
                        let w = Int(dims.width)
                        let h = Int(dims.height)
                        if w > 0 && h > 0 && (w != self.streamWidth || h != self.streamHeight) {
                            self.streamWidth = w
                            self.streamHeight = h
                            let cb = self.onVideoDimensionsChanged
                            DispatchQueue.main.async {
                                cb?(w, h)
                            }
                        }
                    }
                }
            }
        }

        guard !vclNALs.isEmpty, let fmt = formatDesc else { return }

        var avccData = [UInt8]()
        for nal in vclNALs {
            var lenBE = UInt32(nal.count).bigEndian
            withUnsafeBytes(of: &lenBE) { avccData.append(contentsOf: $0) }
            avccData.append(contentsOf: nal)
        }

        var blockBuf: CMBlockBuffer?
        let createStatus = CMBlockBufferCreateWithMemoryBlock(
            allocator: kCFAllocatorDefault,
            memoryBlock: nil,
            blockLength: avccData.count,
            blockAllocator: kCFAllocatorDefault,
            customBlockSource: nil,
            offsetToData: 0,
            dataLength: avccData.count,
            flags: 0,
            blockBufferOut: &blockBuf
        )
        guard createStatus == kCMBlockBufferNoErr, let validBlock = blockBuf else { return }

        let replaceStatus = avccData.withUnsafeBytes { rawBuf -> OSStatus in
            guard let base = rawBuf.baseAddress else { return -1 }
            return CMBlockBufferReplaceDataBytes(
                with: base,
                blockBuffer: validBlock,
                offsetIntoDestination: 0,
                dataLength: avccData.count
            )
        }
        guard replaceStatus == kCMBlockBufferNoErr else { return }

        var sampleBuf: CMSampleBuffer?
        let sampleSizeArray = [avccData.count]
        var timing = CMSampleTimingInfo(
            duration: CMTime(value: 1, timescale: 60),
            presentationTimeStamp: CMTime(value: Int64(decodedFrames), timescale: 60),
            decodeTimeStamp: .invalid
        )
        let sbStatus = CMSampleBufferCreateReady(
            allocator: kCFAllocatorDefault,
            dataBuffer: validBlock,
            formatDescription: fmt,
            sampleCount: 1,
            sampleTimingEntryCount: 1,
            sampleTimingArray: &timing,
            sampleSizeEntryCount: 1,
            sampleSizeArray: sampleSizeArray,
            sampleBufferOut: &sampleBuf
        )
        guard sbStatus == noErr, let validSample = sampleBuf else { return }

        if let attachments = CMSampleBufferGetSampleAttachmentsArray(validSample, createIfNecessary: true),
           CFArrayGetCount(attachments) > 0,
           let rawDict = CFArrayGetValueAtIndex(attachments, 0) {
            let dict = Unmanaged<CFMutableDictionary>.fromOpaque(rawDict).takeUnretainedValue()
            CFDictionarySetValue(
                dict,
                Unmanaged.passUnretained(kCMSampleAttachmentKey_DisplayImmediately).toOpaque(),
                Unmanaged.passUnretained(kCFBooleanTrue).toOpaque()
            )
        }

        decodedFrames += 1
        // Enqueue directly on the high-priority RTP demuxer thread (AVSampleBufferDisplayLayer.enqueue is thread-safe)
        // so Main-Thread UI / mouse events NEVER delay or stutter video frames!
        if let layer = self.displayLayer {
            if layer.status == .failed || formatUpdated {
                layer.flush()
            }
            layer.enqueue(validSample)
        }
    }
}

// MARK: - Interactive DeX Desktop Video View (Mouse / Trackpad / Keyboard -> UIBC)

final class DeXInteractiveView: NSView, NSTextInputClient {
    let displayLayer = AVSampleBufferDisplayLayer()
    weak var uibc: UIBCClient?
    weak var daemonInput: DaemonInputClient?
    var onSpecialKeyEvent: ((Int) -> Void)?
    var onRightClick: ((Int, Int) -> Void)?
    var onCommitTextSync: ((Int, String) -> Void)?
    var onCommandShortcut: ((String) -> Void)?
    var onFilesDropped: (([URL]) -> Void)?

    var isPhoneMirrorMode = false
    var isWifiLAN = false
    var phoneDisplayWidth: CGFloat = 1248.0
    var phoneDisplayHeight: CGFloat = 1972.0
    var streamWidth: CGFloat = 1920.0
    var streamHeight: CGFloat = 1080.0

    private var hoverTrackingArea: NSTrackingArea?
    private var lastHoverTime: TimeInterval = 0
    private var lastHoverNX: Float = -1
    private var lastHoverNY: Float = -1
    private var isPrimaryMouseDown = false
    private var lastMouseButtonTime: TimeInterval = 0
    private var lastDragTime: TimeInterval = 0
    private var isScrollDragging = false
    private var scrollCurrentX: Double = 960.0
    private var scrollCurrentY: Double = 540.0
    private var scrollVelX: Double = 0.0
    private var scrollVelY: Double = 0.0
    private var lastScrollSendTime: TimeInterval = 0
    private var lastSignificantScrollTime: TimeInterval = 0
    private var scrollEndWorkItem: DispatchWorkItem?

    // Trackpad 2-finger Pinch-to-Zoom state
    private var isPinching = false
    private var pinchCenterX: Double = 960.0
    private var pinchCenterY: Double = 540.0
    private var pinchSpan: Double = 140.0
    private var pinchEndWorkItem: DispatchWorkItem?

    // NSTextInputClient state for macOS Vietnamese Telex/VNI, OpenKey/EVKey, and Unicode IME
    private var markedTextStorage: String = ""
    private var displayedMarkedText: String = ""
    private var markedSelectedRange: NSRange = NSRange(location: NSNotFound, length: 0)
    private var handledByInputContext = false
    private let textDispatchQueue = DispatchQueue(label: "com.fold8.dex.textinput", qos: .userInteractive)

    override init(frame frameRect: NSRect) {
        super.init(frame: frameRect)
        wantsLayer = true
        let scale = NSScreen.main?.backingScaleFactor ?? 2.0
        layer?.contentsScale = scale
        layer?.masksToBounds = true
        layer?.backgroundColor = NSColor.black.cgColor
        displayLayer.contentsScale = scale
        displayLayer.videoGravity = .resizeAspect
        displayLayer.backgroundColor = NSColor.black.cgColor
        displayLayer.magnificationFilter = .linear
        displayLayer.minificationFilter = .trilinear
        displayLayer.allowsEdgeAntialiasing = false
        displayLayer.shouldRasterize = false
        displayLayer.preventsDisplaySleepDuringVideoPlayback = true
        layer?.addSublayer(displayLayer)
        registerForDraggedTypes([.fileURL])
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    override func viewDidMoveToWindow() {
        super.viewDidMoveToWindow()
        updateLayerBackingScale()
    }

    override func viewDidChangeBackingProperties() {
        super.viewDidChangeBackingProperties()
        updateLayerBackingScale()
    }

    private func updateLayerBackingScale() {
        let scale = window?.backingScaleFactor ?? NSScreen.main?.backingScaleFactor ?? 2.0
        layer?.contentsScale = scale
        displayLayer.contentsScale = scale
    }

    override func layout() {
        super.layout()
        updateLayerBackingScale()
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        let bw = max(1.0, bounds.width)
        let bh = max(1.0, bounds.height)
        let sw = max(1.0, streamWidth)
        let sh = max(1.0, streamHeight)
        let wfdAspect: CGFloat = sw / sh
        let phoneAspect = max(0.2, phoneDisplayWidth / max(1.0, phoneDisplayHeight))
        if isPhoneMirrorMode && phoneAspect < wfdAspect {
            let viewAspect = bw / bh
            let phoneRect: NSRect
            if viewAspect > phoneAspect {
                let pw = bh * phoneAspect
                phoneRect = NSRect(x: (bw - pw) / 2.0, y: 0, width: pw, height: bh)
            } else {
                let ph = bw / phoneAspect
                phoneRect = NSRect(x: 0, y: (bh - ph) / 2.0, width: bw, height: ph)
            }
            let layerH = phoneRect.height
            let layerW = layerH * wfdAspect
            let layerX = phoneRect.midX - (layerW / 2.0)
            let layerY = phoneRect.minY
            displayLayer.frame = NSRect(x: layerX, y: layerY, width: layerW, height: layerH)
        } else {
            displayLayer.frame = bounds
        }
        CATransaction.commit()
    }

    override var acceptsFirstResponder: Bool { true }
    override func acceptsFirstMouse(for event: NSEvent?) -> Bool { true }

    override func updateTrackingAreas() {
        super.updateTrackingAreas()
        if let existing = hoverTrackingArea {
            removeTrackingArea(existing)
        }
        let area = NSTrackingArea(
            rect: bounds,
            options: [.mouseEnteredAndExited, .mouseMoved, .activeInKeyWindow, .inVisibleRect],
            owner: self,
            userInfo: nil
        )
        addTrackingArea(area)
        hoverTrackingArea = area
    }

    private func normalizedDisplayCoordinates(for event: NSEvent) -> (nx: Float, ny: Float) {
        let pt = convert(event.locationInWindow, from: nil)
        let bw = max(1.0, bounds.width)
        let bh = max(1.0, bounds.height)
        let sw = max(1.0, streamWidth)
        let sh = max(1.0, streamHeight)
        let wfdAspect: CGFloat = sw / sh
        let phoneAspect = max(0.2, phoneDisplayWidth / max(1.0, phoneDisplayHeight))

        let contentRect: NSRect
        if isPhoneMirrorMode && phoneAspect < wfdAspect {
            let viewAspect = bw / bh
            if viewAspect > phoneAspect {
                let pw = bh * phoneAspect
                contentRect = NSRect(x: (bw - pw) / 2.0, y: 0, width: pw, height: bh)
            } else {
                let ph = bw / phoneAspect
                contentRect = NSRect(x: 0, y: (bh - ph) / 2.0, width: bw, height: ph)
            }
        } else {
            let currentAspect = bw / bh
            if currentAspect > wfdAspect {
                let vw = bh * wfdAspect
                contentRect = NSRect(x: (bw - vw) / 2.0, y: 0, width: vw, height: bh)
            } else {
                let vh = bw / wfdAspect
                contentRect = NSRect(x: 0, y: (bh - vh) / 2.0, width: bw, height: vh)
            }
        }
        let nx = max(0.0, min(1.0, (pt.x - contentRect.minX) / max(1.0, contentRect.width)))
        let ny = max(0.0, min(1.0, 1.0 - ((pt.y - contentRect.minY) / max(1.0, contentRect.height))))
        return (Float(nx), Float(ny))
    }

    override func mouseMoved(with event: NSEvent) {
        super.mouseMoved(with: event)
        // Only send desktop hover cursor (ACTION_HOVER_MOVE) in DeX desktop mode;
        // Phone Mirror (Display 0) is touch-first and 60Hz mouse hover causes HOVER_ENTER/EXIT churn against UIBC touch.
        guard !isPhoneMirrorMode else { return }
        guard let input = daemonInput, !isPrimaryMouseDown, !isScrollDragging, !isPinching else { return }
        guard window?.isKeyWindow == true else { return }
        let now = ProcessInfo.processInfo.systemUptime
        // Suppress hover briefly after clicks/releases so INPT hover never races with UIBC clicks over Wi-Fi
        if now - lastMouseButtonTime < 0.08 { return }
        let minInterval: TimeInterval = isWifiLAN ? 0.032 : 0.016
        if now - lastHoverTime < minInterval { return }
        let p = normalizedDisplayCoordinates(for: event)
        let minDelta: Float = isWifiLAN ? 0.0015 : 0.0005
        if abs(p.nx - lastHoverNX) < minDelta && abs(p.ny - lastHoverNY) < minDelta { return }
        lastHoverTime = now
        lastHoverNX = p.nx
        lastHoverNY = p.ny
        input.sendHover(nx: p.nx, ny: p.ny)
    }

    private var activeXBounds: (min: Double, max: Double) {
        let sw = Double(max(1.0, streamWidth))
        let sh = Double(max(1.0, streamHeight))
        let wfdAspect = CGFloat(sw / sh)
        let phoneAspect = max(0.2, phoneDisplayWidth / max(1.0, phoneDisplayHeight))
        if isPhoneMirrorMode && phoneAspect < wfdAspect {
            let realW = sh * Double(phoneAspect)
            let pillar = (sw - realW) / 2.0
            return (pillar + 20.0, sw - pillar - 20.0)
        }
        return (40.0, sw - 40.0)
    }

    private func dexCoordinates(for event: NSEvent) -> (x: Int, y: Int) {
        let pt = convert(event.locationInWindow, from: nil)
        let bw = max(1.0, bounds.width)
        let bh = max(1.0, bounds.height)
        let sw = max(1.0, streamWidth)
        let sh = max(1.0, streamHeight)
        let targetAspect: CGFloat = sw / sh
        let phoneAspect = max(0.2, phoneDisplayWidth / max(1.0, phoneDisplayHeight))

        var videoRect = bounds
        if isPhoneMirrorMode && phoneAspect < targetAspect {
            videoRect = displayLayer.frame
        } else {
            let currentAspect = bw / bh
            if currentAspect > targetAspect {
                let vw = bh * targetAspect
                videoRect = NSRect(x: (bw - vw) / 2.0, y: 0, width: vw, height: bh)
            } else {
                let vh = bw / targetAspect
                videoRect = NSRect(x: 0, y: (bh - vh) / 2.0, width: bw, height: vh)
            }
        }

        let normX = (pt.x - videoRect.minX) / max(1.0, videoRect.width)
        let normY = 1.0 - ((pt.y - videoRect.minY) / max(1.0, videoRect.height))

        let maxW = max(1, Int(sw) - 1)
        let maxH = max(1, Int(sh) - 1)
        let dx = max(0, min(maxW, Int(normX * sw)))
        let dy = max(0, min(maxH, Int(normY * sh)))
        return (dx, dy)
    }

    private func finishScrollDragIfNeeded() {
        scrollEndWorkItem?.cancel()
        scrollEndWorkItem = nil
        guard isScrollDragging else { return }
        isScrollDragging = false
        let now = ProcessInfo.processInfo.systemUptime
        let xb = activeXBounds
        let maxH = Double(max(100.0, streamHeight - 40.0))
        // Preserve swipe velocity at finger lift-off so Android's VelocityTracker triggers OverScroller inertia fling
        if (now - lastSignificantScrollTime) < 0.085 && hypot(scrollVelX, scrollVelY) >= 4.0 {
            let step1X = max(xb.min, min(xb.max, scrollCurrentX + scrollVelX * 0.65))
            let step1Y = max(40.0, min(maxH, scrollCurrentY + scrollVelY * 0.65))
            let step2X = max(xb.min, min(xb.max, step1X + scrollVelX * 0.65))
            let step2Y = max(40.0, min(maxH, step1Y + scrollVelY * 0.65))
            uibc?.sendTouch(action: 2, x: Int(round(step1X)), y: Int(round(step1Y)))
            uibc?.sendTouch(action: 1, x: Int(round(step2X)), y: Int(round(step2Y)))
        } else {
            uibc?.sendTouch(action: 1, x: Int(round(scrollCurrentX)), y: Int(round(scrollCurrentY)))
        }
        scrollVelX = 0.0
        scrollVelY = 0.0
    }

    private func finishPinchIfNeeded() {
        pinchEndWorkItem?.cancel()
        pinchEndWorkItem = nil
        guard isPinching else { return }
        isPinching = false
        let xb = activeXBounds
        let minX = Int(round(xb.min))
        let maxX = Int(round(xb.max))
        let maxY = max(100, Int(streamHeight) - 20)
        let cx = Int(round(pinchCenterX))
        let cy = Int(round(pinchCenterY))
        let half = Int(round(pinchSpan))
        uibc?.sendTouch(action: 1, pointerId: 1, x: min(maxX, cx + half), y: min(maxY, cy + half))
        uibc?.sendTouch(action: 1, pointerId: 0, x: max(minX, cx - half), y: max(20, cy - half))
    }

    override func mouseDown(with event: NSEvent) {
        finishScrollDragIfNeeded()
        finishPinchIfNeeded()
        resetMarkedComposition()
        isPrimaryMouseDown = true
        lastMouseButtonTime = ProcessInfo.processInfo.systemUptime
        daemonInput?.cancelPendingHover()
        if isPhoneMirrorMode { daemonInput?.sendUserActivityPokeThrottled() }
        window?.makeFirstResponder(self)
        let c = dexCoordinates(for: event)
        uibc?.sendTouch(action: 0, x: c.x, y: c.y)
    }

    override func mouseDragged(with event: NSEvent) {
        let now = ProcessInfo.processInfo.systemUptime
        let minInterval: TimeInterval = isWifiLAN ? 0.014 : 0.006
        if now - lastDragTime < minInterval { return }
        lastDragTime = now
        if isPhoneMirrorMode { daemonInput?.sendUserActivityPokeThrottled() }
        let c = dexCoordinates(for: event)
        uibc?.sendTouchMoveCoalesced(x: c.x, y: c.y)
    }

    override func mouseUp(with event: NSEvent) {
        isPrimaryMouseDown = false
        lastMouseButtonTime = ProcessInfo.processInfo.systemUptime
        let c = dexCoordinates(for: event)
        uibc?.sendTouch(action: 1, x: c.x, y: c.y)
    }

    override func rightMouseDown(with event: NSEvent) {
        finishScrollDragIfNeeded()
        finishPinchIfNeeded()
        resetMarkedComposition()
        if isPhoneMirrorMode || event.modifierFlags.contains(.command) {
            onSpecialKeyEvent?(4) // Phone Mirror Right-Click or Cmd + Right-Click -> Android BACK
            return
        }
        let c = dexCoordinates(for: event)
        if let rc = onRightClick {
            rc(c.x, c.y) // Native DeX Desktop Right-Click Context Menu
        } else {
            onSpecialKeyEvent?(4)
        }
    }

    override func otherMouseDown(with event: NSEvent) {
        finishScrollDragIfNeeded()
        finishPinchIfNeeded()
        onSpecialKeyEvent?(4) // Middle click / Mouse side button -> Android BACK
    }

    override func magnify(with event: NSEvent) {
        finishScrollDragIfNeeded()
        if event.phase == .ended || event.phase == .cancelled {
            finishPinchIfNeeded()
            return
        }

        let xb = activeXBounds
        let minX = Int(round(xb.min))
        let maxX = Int(round(xb.max))
        let sh = Int(max(200.0, streamHeight))
        let maxY = sh - 20
        let maxSpan = max(80.0, (xb.max - xb.min) * 0.42)

        if !isPinching {
            let c = dexCoordinates(for: event)
            pinchCenterX = max(xb.min + 60.0, min(xb.max - 60.0, Double(c.x)))
            pinchCenterY = Double(max(180, min(sh - 180, c.y)))
            pinchSpan = min(130.0, maxSpan * 0.6)
            isPinching = true
            let cx = Int(round(pinchCenterX))
            let cy = Int(round(pinchCenterY))
            let half = Int(round(pinchSpan))
            uibc?.sendTouch(action: 0, pointerId: 0, x: max(minX, cx - half), y: max(20, cy - half))
            uibc?.sendTouch(action: 0, pointerId: 1, x: min(maxX, cx + half), y: min(maxY, cy + half))
        }

        pinchSpan = max(30.0, min(maxSpan, pinchSpan * (1.0 + Double(event.magnification) * 1.35)))
        let cx = Int(round(pinchCenterX))
        let cy = Int(round(pinchCenterY))
        let half = Int(round(pinchSpan))
        uibc?.sendTouch(action: 2, pointerId: 0, x: max(minX, cx - half), y: max(20, cy - half))
        uibc?.sendTouch(action: 2, pointerId: 1, x: min(maxX, cx + half), y: min(maxY, cy + half))

        pinchEndWorkItem?.cancel()
        let work = DispatchWorkItem { [weak self] in
            self?.finishPinchIfNeeded()
        }
        pinchEndWorkItem = work
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.35, execute: work)
    }

    override func scrollWheel(with event: NSEvent) {
        // Physical mouse wheel detection:
        // Standard notched mice report !hasPreciseScrollingDeltas; Logitech MX Master / Logi Options+ / Mos / SmoothScroll
        // report hasPreciseScrollingDeltas == true with empty phase & momentumPhase.
        // Only Apple Trackpad / Magic Mouse gestures have non-empty phase or momentumPhase.
        let isPhysicalMouseWheel = !event.hasPreciseScrollingDeltas || (event.phase.isEmpty && event.momentumPhase.isEmpty)
        if isPhysicalMouseWheel {
            finishScrollDragIfNeeded()
            func normalizeWheelDelta(_ raw: Double, precise: Bool) -> Float {
                guard abs(raw) >= 0.01 else { return 0 }
                let sign: Double = raw >= 0 ? 1.0 : -1.0
                let mag = abs(raw)
                if precise {
                    // Pixel-based smooth physical wheel (Logi Options+, Mos, high-res free-spin)
                    let scaled = min(3.5, max(0.08, mag / 26.0))
                    return Float(sign * scaled)
                } else {
                    // Discrete line-notched wheel: proportional scaling without over-amplifying small ticks
                    let scaled = (mag < 0.5) ? (mag * 1.2) : min(3.5, 0.55 + log2(1.0 + mag) * 0.78)
                    return Float(sign * scaled)
                }
            }
            let precise = event.hasPreciseScrollingDeltas
            let vscroll = normalizeWheelDelta(Double(event.scrollingDeltaY), precise: precise)
            let hscroll = normalizeWheelDelta(-Double(event.scrollingDeltaX), precise: precise)
            guard vscroll != 0 || hscroll != 0 else { return }
            let p = normalizedDisplayCoordinates(for: event)
            if let input = daemonInput {
                input.sendScroll(nx: p.nx, ny: p.ny, hscroll: hscroll, vscroll: vscroll)
                return
            }
        }

        // Precision Trackpad: Trigger velocity-preserved lift-off as soon as fingers release so Android's native 60fps OverScroller flings smoothly
        if !event.momentumPhase.isEmpty {
            finishScrollDragIfNeeded()
            return
        }

        if event.phase == .ended || event.phase == .cancelled {
            finishScrollDragIfNeeded()
            return
        }

        if event.phase == .mayBegin && abs(event.scrollingDeltaX) < 0.1 && abs(event.scrollingDeltaY) < 0.1 {
            return
        }

        let scale: Double = event.hasPreciseScrollingDeltas ? 2.05 : 36.0
        let dx = Double(event.scrollingDeltaX) * scale
        let dy = Double(event.scrollingDeltaY) * scale
        let hypotLen = hypot(dx, dy)
        guard hypotLen >= 0.25 else { return }

        let now = ProcessInfo.processInfo.systemUptime
        let xb = activeXBounds
        let sh = Double(max(200.0, streamHeight))
        let minY = 40.0
        let maxY = sh - 40.0

        if !isScrollDragging {
            let anchor = dexCoordinates(for: event)
            let startX = max(xb.min + 30.0, min(xb.max - 30.0, Double(anchor.x)))
            let startY = max(80.0, min(sh - 80.0, Double(anchor.y)))
            isScrollDragging = true
            scrollVelX = dx
            scrollVelY = dy
            lastSignificantScrollTime = now

            // 1. Send ACTION_DOWN at the current mouse cursor location
            uibc?.sendTouch(action: 0, x: Int(round(startX)), y: Int(round(startY)))

            // 2. Send a 12px touch-slop primer ACTION_MOVE so Android enters scroll drag state immediately
            let ux = dx / hypotLen
            let uy = dy / hypotLen
            let primerX = max(xb.min, min(xb.max, startX + ux * 12.0))
            let primerY = max(minY, min(maxY, startY + uy * 12.0))
            uibc?.sendTouch(action: 2, x: Int(round(primerX)), y: Int(round(primerY)))

            // 3. Apply the initial scroll delta immediately
            scrollCurrentX = max(xb.min, min(xb.max, primerX + dx))
            scrollCurrentY = max(minY, min(maxY, primerY + dy))
            uibc?.sendTouch(action: 2, x: Int(round(scrollCurrentX)), y: Int(round(scrollCurrentY)))
            lastScrollSendTime = now
        } else {
            if hypotLen >= 3.0 {
                scrollVelX = scrollVelX * 0.35 + dx * 0.65
                scrollVelY = scrollVelY * 0.35 + dy * 0.65
                lastSignificantScrollTime = now
            }

            var nextX = scrollCurrentX + dx
            var nextY = scrollCurrentY + dy

            // Seamlessly wrap around if a long continuous scroll approaches the display edge
            if nextX < (xb.min + 20.0) || nextX > (xb.max - 20.0) || nextY < 65.0 || nextY > (sh - 65.0) {
                uibc?.sendTouch(action: 1, x: Int(round(scrollCurrentX)), y: Int(round(scrollCurrentY)))
                let anchor = dexCoordinates(for: event)
                let resetX = max(xb.min + 45.0, min(xb.max - 45.0, Double(anchor.x)))
                let resetY = max(120.0, min(sh - 120.0, Double(anchor.y)))
                uibc?.sendTouch(action: 0, x: Int(round(resetX)), y: Int(round(resetY)))
                let ux = dx / hypotLen
                let uy = dy / hypotLen
                let primerX = max(xb.min, min(xb.max, resetX + ux * 12.0))
                let primerY = max(minY, min(maxY, resetY + uy * 12.0))
                uibc?.sendTouch(action: 2, x: Int(round(primerX)), y: Int(round(primerY)))
                nextX = primerX + dx
                nextY = primerY + dy
            }

            scrollCurrentX = max(xb.min, min(xb.max, nextX))
            scrollCurrentY = max(minY, min(maxY, nextY))

            if !event.hasPreciseScrollingDeltas || (now - lastScrollSendTime >= 0.005) {
                lastScrollSendTime = now
                uibc?.sendTouch(action: 2, x: Int(round(scrollCurrentX)), y: Int(round(scrollCurrentY)))
            }
        }

        scrollEndWorkItem?.cancel()
        let timeout: TimeInterval = event.phase.isEmpty ? 0.12 : 0.35
        let work = DispatchWorkItem { [weak self] in
            self?.finishScrollDragIfNeeded()
        }
        scrollEndWorkItem = work
        DispatchQueue.main.asyncAfter(deadline: .now() + timeout, execute: work)
    }

    // MARK: - Drag & Drop File Transfer (Finder -> DeX /sdcard/Download)

    override func draggingEntered(_ sender: NSDraggingInfo) -> NSDragOperation {
        if let urls = sender.draggingPasteboard.readObjects(forClasses: [NSURL.self], options: [.urlReadingFileURLsOnly: true]) as? [URL],
           !urls.isEmpty {
            layer?.borderWidth = 3.0
            layer?.borderColor = NSColor(calibratedRed: 37.0/255.0, green: 99.0/255.0, blue: 235.0/255.0, alpha: 0.95).cgColor
            return .copy
        }
        return []
    }

    override func draggingExited(_ sender: NSDraggingInfo?) {
        layer?.borderWidth = 0.0
    }

    override func performDragOperation(_ sender: NSDraggingInfo) -> Bool {
        layer?.borderWidth = 0.0
        guard let urls = sender.draggingPasteboard.readObjects(forClasses: [NSURL.self], options: [.urlReadingFileURLsOnly: true]) as? [URL],
              !urls.isEmpty else {
            return false
        }
        onFilesDropped?(urls)
        return true
    }

    // MARK: - Keyboard, macOS Command Shortcuts (Cmd+A/C/V/X/Z), and Vietnamese NSTextInputClient

    private func resetMarkedComposition() {
        inputContext?.discardMarkedText()
        markedTextStorage = ""
        displayedMarkedText = ""
        markedSelectedRange = NSRange(location: NSNotFound, length: 0)
    }

    override func keyDown(with event: NSEvent) {
        if isPhoneMirrorMode { daemonInput?.sendUserActivityPokeThrottled() }
        let flags = event.modifierFlags.intersection(.deviceIndependentFlagsMask)

        // Handle macOS Command (⌘) shortcuts -> Universal Clipboard, Continuity & DeX Ctrl shortcuts
        if flags.contains(.command) {
            resetMarkedComposition()
            let keyChar = event.charactersIgnoringModifiers?.lowercased() ?? ""
            if flags.contains(.shift) {
                switch keyChar {
                case "s":
                    onCommandShortcut?("CAPTURE_SCREENSHOT")
                    return
                case "c":
                    onCommandShortcut?("PULL_LATEST_IMAGE")
                    return
                case "u":
                    onCommandShortcut?("HANDOFF_URL_TO_PHONE")
                    return
                default:
                    break
                }
                switch event.keyCode {
                case 1: onCommandShortcut?("CAPTURE_SCREENSHOT"); return // Cmd + Shift + S
                case 8: onCommandShortcut?("PULL_LATEST_IMAGE"); return  // Cmd + Shift + C
                case 32: onCommandShortcut?("HANDOFF_URL_TO_PHONE"); return // Cmd + Shift + U
                default: break
                }
            }
            switch keyChar {
            case "a":
                onCommandShortcut?("SELECT_ALL")
                return
            case "c":
                onCommandShortcut?("COPY")
                return
            case "x":
                onCommandShortcut?("CUT")
                return
            case "v":
                onCommandShortcut?("PASTE")
                return
            case "z":
                onCommandShortcut?(flags.contains(.shift) ? "REDO" : "UNDO")
                return
            case "[":
                onSpecialKeyEvent?(4) // Cmd + [ -> Android BACK
                return
            case "f":
                if flags.contains(.control) {
                    window?.toggleFullScreen(nil)
                    return
                }
            default:
                break
            }
            // Fallback by hardware keyCode when using non-Latin layouts
            switch event.keyCode {
            case 0: onCommandShortcut?("SELECT_ALL"); return
            case 8: onCommandShortcut?("COPY"); return
            case 7: onCommandShortcut?("CUT"); return
            case 9: onCommandShortcut?("PASTE"); return
            case 6: onCommandShortcut?(flags.contains(.shift) ? "REDO" : "UNDO"); return
            case 33: onSpecialKeyEvent?(4); return // Cmd + [ -> Android BACK
            case 3:
                if flags.contains(.control) {
                    window?.toggleFullScreen(nil)
                    return
                }
            default: break
            }
        }

        // Special navigation / control keys
        switch event.keyCode {
        case 36, 76: // Return / Enter
            resetMarkedComposition()
            enqueueKeyTap(13)
            return
        case 48: // Tab
            resetMarkedComposition()
            enqueueKeyTap(9)
            return
        case 53: // Escape
            resetMarkedComposition()
            enqueueKeyTap(27)
            return
        case 123: // Left Arrow
            resetMarkedComposition()
            onSpecialKeyEvent?(21)
            return
        case 124: // Right Arrow
            resetMarkedComposition()
            onSpecialKeyEvent?(22)
            return
        case 125: // Down Arrow
            resetMarkedComposition()
            onSpecialKeyEvent?(20)
            return
        case 126: // Up Arrow
            resetMarkedComposition()
            onSpecialKeyEvent?(19)
            return
        case 51: // Backspace / Delete
            if markedTextStorage.isEmpty {
                enqueueKeyTap(8)
                return
            }
        default:
            break
        }

        handledByInputContext = false
        if let ctx = inputContext {
            ctx.handleEvent(event)
        }
        if !handledByInputContext {
            interpretKeyEvents([event])
        }
        if !handledByInputContext {
            if event.keyCode == 51 {
                resetMarkedComposition()
                enqueueKeyTap(8)
                return
            }
            if let chars = event.characters, !chars.isEmpty {
                syncMarkedDiffToDeX(targetText: chars, extraDelete: 0, isFinalCommit: true)
            }
        }
    }

    override func keyUp(with event: NSEvent) {
        // Key taps and text commits are handled atomically in keyDown / NSTextInputClient
    }

    private func enqueueKeyTap(_ asciiCode: UInt16) {
        textDispatchQueue.async { [weak self] in
            guard let self = self else { return }
            self.uibc?.sendKey(action: 3, key1: asciiCode)
            self.uibc?.sendKey(action: 4, key1: asciiCode)
        }
    }

    private func syncMarkedDiffToDeX(targetText: String, extraDelete: Int, isFinalCommit: Bool) {
        let oldChars = Array(displayedMarkedText)
        let newChars = Array(targetText)

        var common = 0
        let minLen = min(oldChars.count, newChars.count)
        while common < minLen && oldChars[common] == newChars[common] {
            common += 1
        }

        let deleteCount = (oldChars.count - common) + max(0, extraDelete)
        let appendStr = String(newChars[common..<newChars.count])
        displayedMarkedText = isFinalCommit ? "" : targetText

        guard deleteCount > 0 || !appendStr.isEmpty else { return }

        // Fast path: pure single printable ASCII character with no backspace needed
        if deleteCount == 0 && appendStr.count == 1,
           let scalar = appendStr.unicodeScalars.first,
           appendStr.unicodeScalars.count == 1,
           scalar.value >= 32 && scalar.value <= 126 {
            let code = UInt16(scalar.value)
            enqueueKeyTap(code)
            return
        }

        // Fast path: only backspaces needed (e.g. deleting inside marked text)
        if appendStr.isEmpty && deleteCount > 0 {
            textDispatchQueue.async { [weak self] in
                guard let self = self else { return }
                for _ in 0..<deleteCount {
                    self.uibc?.sendKey(action: 3, key1: 8)
                    self.uibc?.sendKey(action: 4, key1: 8)
                }
            }
            return
        }

        // Unicode / Vietnamese accented composition or multi-character commit
        textDispatchQueue.async { [weak self] in
            self?.onCommitTextSync?(deleteCount, appendStr)
        }
    }

    // MARK: - NSTextInputClient Protocol Implementation

    func insertText(_ string: Any, replacementRange: NSRange) {
        handledByInputContext = true
        let committed: String
        if let attr = string as? NSAttributedString {
            committed = attr.string
        } else if let s = string as? String {
            committed = s
        } else {
            committed = ""
        }
        let extraDel = (displayedMarkedText.isEmpty && replacementRange.location != NSNotFound && replacementRange.length > 0)
            ? replacementRange.length : 0
        markedTextStorage = ""
        markedSelectedRange = NSRange(location: NSNotFound, length: 0)
        syncMarkedDiffToDeX(targetText: committed, extraDelete: extraDel, isFinalCommit: true)
    }

    func setMarkedText(_ string: Any, selectedRange: NSRange, replacementRange: NSRange) {
        handledByInputContext = true
        let newMarked: String
        if let attr = string as? NSAttributedString {
            newMarked = attr.string
        } else if let s = string as? String {
            newMarked = s
        } else {
            newMarked = ""
        }
        let extraDel = (displayedMarkedText.isEmpty && replacementRange.location != NSNotFound && replacementRange.length > 0)
            ? replacementRange.length : 0
        markedTextStorage = newMarked
        markedSelectedRange = selectedRange
        syncMarkedDiffToDeX(targetText: newMarked, extraDelete: extraDel, isFinalCommit: false)
    }

    func unmarkText() {
        markedTextStorage = ""
        displayedMarkedText = ""
        markedSelectedRange = NSRange(location: NSNotFound, length: 0)
    }

    func selectedRange() -> NSRange {
        return markedSelectedRange
    }

    func markedRange() -> NSRange {
        if markedTextStorage.isEmpty {
            return NSRange(location: NSNotFound, length: 0)
        }
        return NSRange(location: 0, length: (markedTextStorage as NSString).length)
    }

    func hasMarkedText() -> Bool {
        return !markedTextStorage.isEmpty
    }

    func attributedSubstring(forProposedRange range: NSRange, actualRange: NSRangePointer?) -> NSAttributedString? {
        return nil
    }

    func validAttributesForMarkedText() -> [NSAttributedString.Key] {
        return []
    }

    func firstRect(forCharacterRange range: NSRange, actualRange: NSRangePointer?) -> NSRect {
        guard let win = window else { return .zero }
        let localRect = NSRect(x: bounds.midX, y: bounds.midY, width: 1, height: 20)
        return win.convertToScreen(convert(localRect, to: nil))
    }

    func characterIndex(for point: NSPoint) -> Int {
        return 0
    }
}

// MARK: - Native WFD RTSP + RTP-over-TCP + UIBC Sink Session

final class WFDSinkSession {
    let useWifiLAN: Bool
    let phoneIP: String
    let notifyPhoneIP: String
    let targetWidth: Int
    let targetHeight: Int
    let fps: Int
    let wfdMode: Int
    let foldInnerScreen: Bool
    let alreadyTriggeredOnPhone: Bool
    let authToken: String
    var suppressDisconnectCleanup = false
    let uibc = UIBCClient()
    let daemonInput = DaemonInputClient()
    let demuxer: WFDTSStreamDemuxer
    let onLog: (String) -> Void
    let onStatusUpdate: (String) -> Void
    let onSessionEnded: () -> Void
    let runADBCommand: ([String]) -> String
    let sendDaemonCommand: (String) -> String?
    let sendPhoneUDP: (String, String) -> Void

    private var rtspFD: Int32 = -1
    private var rtpServerFD: Int32 = -1
    private var rtpConnFD: Int32 = -1
    private var sessionID: String?
    private var myCSeq: Int = 1
    private let stateLock = NSLock()
    private var _isRunning = false
    private var workerThread: Thread?
    private var keepAliveThread: Thread?

    var isRunning: Bool {
        get { stateLock.lock(); defer { stateLock.unlock() }; return _isRunning }
        set { stateLock.lock(); _isRunning = newValue; stateLock.unlock() }
    }

    init(
        useWifiLAN: Bool,
        phoneIP: String,
        notifyPhoneIP: String = "",
        targetWidth: Int = 1920,
        targetHeight: Int = 1080,
        fps: Int,
        wfdMode: Int = 2,
        foldInnerScreen: Bool = false,
        alreadyTriggeredOnPhone: Bool = false,
        authToken: String = "",
        displayLayer: AVSampleBufferDisplayLayer,
        runADBCommand: @escaping ([String]) -> String,
        sendDaemonCommand: @escaping (String) -> String?,
        sendPhoneUDP: @escaping (String, String) -> Void,
        onLog: @escaping (String) -> Void,
        onStatusUpdate: @escaping (String) -> Void,
        onSessionEnded: @escaping () -> Void
    ) {
        self.useWifiLAN = useWifiLAN
        self.phoneIP = phoneIP
        self.notifyPhoneIP = notifyPhoneIP.isEmpty ? phoneIP : notifyPhoneIP
        self.targetWidth = targetWidth
        self.targetHeight = targetHeight
        self.fps = fps
        self.wfdMode = wfdMode
        self.foldInnerScreen = foldInnerScreen
        self.alreadyTriggeredOnPhone = alreadyTriggeredOnPhone
        self.authToken = authToken
        self.demuxer = WFDTSStreamDemuxer(displayLayer: displayLayer)
        self.runADBCommand = runADBCommand
        self.sendDaemonCommand = sendDaemonCommand
        self.sendPhoneUDP = sendPhoneUDP
        self.onLog = onLog
        self.onStatusUpdate = onStatusUpdate
        self.onSessionEnded = onSessionEnded
    }

    func start() {
        guard !isRunning else { return }
        isRunning = true
        let thread = Thread { [weak self] in
            autoreleasepool {
                self?.runLoop()
            }
        }
        thread.name = "Fold8WFDThread"
        thread.qualityOfService = .userInteractive
        workerThread = thread
        thread.start()
    }

    func stop() {
        isRunning = false
        demuxer.stop()
        uibc.closeSocket()
        daemonInput.closeSocket()
        let cFD = rtpConnFD; rtpConnFD = -1
        let sFD = rtpServerFD; rtpServerFD = -1
        let rFD = rtspFD; rtspFD = -1
        if cFD >= 0 { shutdown(cFD, SHUT_RDWR); close(cFD) }
        if sFD >= 0 { shutdown(sFD, SHUT_RDWR); close(sFD) }
        if rFD >= 0 { shutdown(rFD, SHUT_RDWR); close(rFD) }
    }

    func sendUnlockTap() {
        let cx = max(1, uibc.streamWidth / 2)
        let cy = max(1, uibc.streamHeight / 2)
        uibc.sendTouch(action: 0, x: cx, y: cy)
        DispatchQueue.global(qos: .userInteractive).asyncAfter(deadline: .now() + 0.045) { [weak self] in
            self?.uibc.sendTouch(action: 1, x: cx, y: cy)
        }
    }

    func requestIDRKeyframe() {
        let fd = rtspFD
        guard fd >= 0, let sid = sessionID else { return }
        let body = "wfd_idr_request\r\n"
        let msg = "SET_PARAMETER rtsp://\(phoneIP)/wfd1.0 RTSP/1.0\r\nCSeq: \(myCSeq)\r\nSession: \(sid)\r\nContent-Type: text/parameters\r\nContent-Length: \(body.utf8.count)\r\n\r\n\(body)"
        myCSeq += 1
        _ = sendAll(fd: fd, bytes: Array(msg.utf8))
    }

    private func startRTSPKeepAliveLoop(initialBuffer: Data) {
        var rtspBuf = initialBuffer
        let kaThread = Thread { [weak self] in
            var tmp = [UInt8](repeating: 0, count: 2048)
            let delimiter = Data([0x0D, 0x0A, 0x0D, 0x0A])
            while let self = self, self.isRunning, self.rtspFD >= 0 {
                autoreleasepool {
                    let n = recv(self.rtspFD, &tmp, tmp.count, 0)
                    if n > 0 {
                        rtspBuf.append(tmp, count: n)
                        while let range = rtspBuf.range(of: delimiter) {
                            let hdrData = rtspBuf.subdata(in: 0..<range.lowerBound)
                            rtspBuf.removeSubrange(0..<range.upperBound)
                            let hdrStr = String(data: hdrData, encoding: .utf8) ?? ""
                            var cseq = 1
                            var contentLen = 0
                            for line in hdrStr.components(separatedBy: "\r\n") {
                                let low = line.lowercased()
                                if low.hasPrefix("cseq:") {
                                    cseq = Int(line.dropFirst(5).trimmingCharacters(in: .whitespaces)) ?? 1
                                } else if low.hasPrefix("content-length:") {
                                    contentLen = Int(line.dropFirst(15).trimmingCharacters(in: .whitespaces)) ?? 0
                                }
                            }
                            if contentLen > 0 && rtspBuf.count >= contentLen {
                                rtspBuf.removeSubrange(0..<contentLen)
                            }
                            if hdrStr.hasPrefix("GET_PARAMETER") || hdrStr.hasPrefix("SET_PARAMETER") || hdrStr.hasPrefix("OPTIONS") {
                                let ok = "RTSP/1.0 200 OK\r\nCSeq: \(cseq)\r\n\r\n"
                                _ = sendAll(fd: self.rtspFD, bytes: Array(ok.utf8))
                            }
                        }
                    } else if n == 0 {
                        self.isRunning = false
                    } else {
                        let err = errno
                        if err != EINTR && err != EAGAIN && err != EWOULDBLOCK {
                            self.isRunning = false
                        }
                    }
                }
            }
        }
        kaThread.name = "Fold8RTSPKeepAliveThread"
        kaThread.qualityOfService = .userInitiated
        self.keepAliveThread = kaThread
        kaThread.start()
    }

    private func runLoop() {
        defer {
            stop()
            if !suppressDisconnectCleanup {
                if !notifyPhoneIP.isEmpty && notifyPhoneIP != "127.0.0.1" {
                    sendPhoneUDP(notifyPhoneIP, "MAC_DEX_DISCONNECTED")
                }
                _ = sendDaemonCommand("STOP_WFD_DEX")
                if !alreadyTriggeredOnPhone && !useWifiLAN {
                    _ = runADBCommand(["shell", "service call display 15; rm -f /sdcard/Documents/wfd/wfdconfig.txt; settings put secure show_ime_with_hard_keyboard 1"])
                }
                if !useWifiLAN {
                    _ = runADBCommand(["forward", "--remove-all"])
                    _ = runADBCommand(["reverse", "--remove-all"])
                }
            }
            DispatchQueue.main.async { [weak self] in
                self?.onSessionEnded()
            }
        }

        let listenIP = useWifiLAN ? phoneIP : "127.0.0.1"
        let connectHost = useWifiLAN ? phoneIP : "127.0.0.1"

        rtpServerFD = createTCPListener(port: 19000)
        guard rtpServerFD >= 0 else {
            onLog("[Lỗi] Không thể mở cổng TCP 19000 trên Mac để nhận luồng RTP.")
            return
        }

        if useWifiLAN {
            // Pure Wi-Fi LAN session: connects directly to Fold8DeXDaemon (:7240) and WFD RTSP (:7236) without ADB
        } else {
            _ = runADBCommand(["forward", "--remove-all"])
            _ = runADBCommand(["reverse", "--remove-all"])
            _ = runADBCommand(["forward", "tcp:7236", "tcp:7236"])
            _ = runADBCommand(["forward", "tcp:7240", "tcp:7240"])
            _ = runADBCommand(["reverse", "tcp:19000", "tcp:19000"])
        }

        if alreadyTriggeredOnPhone {
            onLog("[+] Nhận tín hiệu trực tiếp từ app Samport trên điện thoại (\(connectHost):7236)!")
            Thread.sleep(forTimeInterval: 0.35)
        } else {
            let effW = (wfdMode == 2) ? targetWidth : 1920
            let effH = (wfdMode == 2) ? targetHeight : 1080
            let effFps = (effW >= 3840) ? 30 : fps
            let brMin = (effW >= 3840) ? 35651584 : (effW >= 2560 ? 29360128 : 24117248)
            let brInit = (effW >= 3840) ? 48234496 : (effW >= 2560 ? 41943040 : 33554432)
            let brMax = (effW >= 3840) ? 65011712 : (effW >= 2560 ? 56623104 : 44040192)
            let qpMin = (effW >= 3840) ? 9 : 8
            let qpMax = (effW >= 3840) ? 20 : 18
            onLog("[*] Đang kích hoạt engine WFD gốc (mode=\(wfdMode), \(effW)x\(effH)@\(effFps), ip=\(listenIP):7236)...")
            let wfdCfgCmd = "mkdir -p /sdcard/Documents/wfd && printf 'width \(effW)\\nheight \(effH)\\nfps \(effFps)\\nvideo_codec R1_H.264\\naudio_codec LPCM\\nhdcp 0\\nr2 0\\nbitrate_min \(brMin)\\nbitrate_init \(brInit)\\nbitrate_max \(brMax)\\nqp_min \(qpMin)\\nqp_max \(qpMax)\\n' > /sdcard/Documents/wfd/wfdconfig.txt && chmod 644 /sdcard/Documents/wfd/wfdconfig.txt"
            if !useWifiLAN {
                _ = runADBCommand(["shell", wfdCfgCmd])
            }
            let transportTok = useWifiLAN ? "WIFI" : "USB"
            let resSuffix = (wfdMode == 2) ? ":\(effW)x\(effH):\(transportTok)" : ":\(transportTok)"
            let authSuffix = authToken.isEmpty ? "" : ":AUTH=\(authToken)"
            let startCmd = "START_WFD_DEX:\(listenIP):\(wfdMode)\(resSuffix)\(authSuffix)"
            SamportLogger.shared.log("WFD", "Sending \(startCmd)")
            let daemonResp = sendDaemonCommand(startCmd)
            if let r = daemonResp, r.hasPrefix("OK:STARTED:") {
                SamportLogger.shared.log("WFD", "Daemon started WFD: \(r)")
                Thread.sleep(forTimeInterval: 0.65)
            } else if let r = daemonResp, (r.hasPrefix("ERR:PHONE_NOT_READY") || r.hasPrefix("AUTH_REQUIRED:")) {
                SamportLogger.shared.log("WFD", "Session gated by phone: \(r)")
                return
            } else {
                SamportLogger.shared.log("WFD", "Daemon command failed (\(daemonResp ?? "nil")) -> aborting WFD start")
                return
            }
        }

        rtspFD = connectTCPSocket(host: connectHost, port: 7236, timeoutSec: 8)
        guard rtspFD >= 0 else {
            onLog("[Lỗi] Không thể kết nối RTSP tới \(connectHost):7236.")
            return
        }
        onLog("[+] Đã kết nối WFD RTSP tới \(connectHost):7236 (\(useWifiLAN ? "Wi-Fi LAN trực tiếp" : "Có dây USB-C Tunnel")).")
        if !notifyPhoneIP.isEmpty && notifyPhoneIP != "127.0.0.1" {
            sendPhoneUDP(notifyPhoneIP, "MAC_DEX_CONNECTED:\(wfdMode)")
        }

        var rtspBuf = Data()
        var uibcPort: UInt16?

        func recvRTSPMessage() -> (headers: String, cseq: Int, body: String)? {
            let delimiter = Data([0x0D, 0x0A, 0x0D, 0x0A])
            var tmp = [UInt8](repeating: 0, count: 4096)
            while rtspBuf.range(of: delimiter) == nil {
                if !isRunning { return nil }
                let n = recv(rtspFD, &tmp, tmp.count, 0)
                if n <= 0 { return nil }
                rtspBuf.append(tmp, count: n)
            }
            guard let range = rtspBuf.range(of: delimiter) else { return nil }
            let headerData = rtspBuf.subdata(in: 0..<range.lowerBound)
            rtspBuf.removeSubrange(0..<range.upperBound)
            let headers = String(data: headerData, encoding: .utf8) ?? ""

            var contentLen = 0
            var cseq = 1
            for line in headers.components(separatedBy: "\r\n") {
                let low = line.lowercased()
                if low.hasPrefix("content-length:") {
                    contentLen = Int(line.dropFirst("content-length:".count).trimmingCharacters(in: .whitespaces)) ?? 0
                } else if low.hasPrefix("cseq:") {
                    cseq = Int(line.dropFirst("cseq:".count).trimmingCharacters(in: .whitespaces)) ?? 1
                }
            }
            while rtspBuf.count < contentLen {
                if !isRunning { return nil }
                let n = recv(rtspFD, &tmp, tmp.count, 0)
                if n <= 0 { return nil }
                rtspBuf.append(tmp, count: n)
            }
            let bodyData = rtspBuf.subdata(in: 0..<contentLen)
            rtspBuf.removeSubrange(0..<contentLen)
            let body = String(data: bodyData, encoding: .utf8) ?? ""
            return (headers, cseq, body)
        }

        while isRunning {
            guard let msg = recvRTSPMessage() else {
                onLog("[*] Kết nối RTSP đã đóng.")
                return
            }
            let firstLine = msg.headers.components(separatedBy: "\r\n").first ?? ""
            if firstLine.hasPrefix("OPTIONS") {
                let m1Reply = "RTSP/1.0 200 OK\r\nCSeq: \(msg.cseq)\r\nPublic: org.wfa.wfd1.0, GET_PARAMETER, SET_PARAMETER\r\n\r\n"
                _ = sendAll(fd: rtspFD, bytes: Array(m1Reply.utf8))
                let m2Req = "OPTIONS * RTSP/1.0\r\nCSeq: \(myCSeq)\r\nRequire: org.wfa.wfd1.0\r\n\r\n"
                myCSeq += 1
                _ = sendAll(fd: rtspFD, bytes: Array(m2Req.utf8))
            } else if firstLine.hasPrefix("GET_PARAMETER") {
                if msg.body.contains("wfd_video_formats") {
                    // Advertise LPCM 00000002 00 (48kHz 16-bit Stereo LPCM) + full 1080p60/QHD60 H.264 Level 5.1 mask (3f)
                    let m3Body =
                        "wfd_video_formats: 38 00 03 3f 003fffff ffffffff 0003ffff 00 0000 0000 00 none none\r\n" +
                        "wfd_audio_codecs: LPCM 00000002 00\r\n" +
                        "wfd_client_rtp_ports: RTP/AVP/TCP;unicast 19000 0 mode=play\r\n" +
                        "wfd_content_protection: none\r\n" +
                        "wfd_uibc_capability: input_category_list=GENERIC, HIDC;generic_cap_list=Keyboard, Mouse, SingleTouch, MultiTouch, Gesture;hidc_cap_list=Keyboard/USB, Mouse/USB, SingleTouch/USB, MultiTouch/USB;port=none\r\n" +
                        "wfd_sec_screensharing: yes\r\n" +
                        "wfd_sec_portrait_display: disable\r\n" +
                        "wfd_sec_rotation: none\r\n" +
                        "wfd_sec_hw_rotation: none\r\n" +
                        "wfd_sec_framerate: \(fps)\r\n"
                    let m3Reply = "RTSP/1.0 200 OK\r\nCSeq: \(msg.cseq)\r\nContent-Type: text/parameters\r\nContent-Length: \(m3Body.utf8.count)\r\n\r\n\(m3Body)"
                    _ = sendAll(fd: rtspFD, bytes: Array(m3Reply.utf8))
                } else {
                    let ok = "RTSP/1.0 200 OK\r\nCSeq: \(msg.cseq)\r\n\r\n"
                    _ = sendAll(fd: rtspFD, bytes: Array(ok.utf8))
                }
            } else if firstLine.hasPrefix("SET_PARAMETER") {
                if let range = msg.body.range(of: #"port=(\d+)"#, options: .regularExpression) {
                    let sub = String(msg.body[range]).replacingOccurrences(of: "port=", with: "")
                    if let p = UInt16(sub) {
                        uibcPort = p
                    }
                }
                let ok = "RTSP/1.0 200 OK\r\nCSeq: \(msg.cseq)\r\n\r\n"
                _ = sendAll(fd: rtspFD, bytes: Array(ok.utf8))

                if msg.body.contains("wfd_trigger_method: SETUP") {
                    let setupReq = "SETUP rtsp://\(listenIP)/wfd1.0/streamid=0 RTSP/1.0\r\nCSeq: \(myCSeq)\r\nTransport: RTP/AVP/TCP;unicast;client_port=19000\r\n\r\n"
                    myCSeq += 1
                    _ = sendAll(fd: rtspFD, bytes: Array(setupReq.utf8))

                    var clientAddr = sockaddr_in()
                    var addrLen = socklen_t(MemoryLayout<sockaddr_in>.size)
                    rtpConnFD = withUnsafeMutablePointer(to: &clientAddr) {
                        $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                            accept(rtpServerFD, $0, &addrLen)
                        }
                    }
                    guard rtpConnFD >= 0 else {
                        onLog("[Lỗi] Fold8 không kết nối RTP-over-TCP tới cổng 19000.")
                        return
                    }
                    var tv = timeval(tv_sec: 2, tv_usec: 0)
                    setsockopt(rtpConnFD, SOL_SOCKET, SO_RCVTIMEO, &tv, socklen_t(MemoryLayout<timeval>.size))
                    var rcvBuf: Int32 = 4 * 1024 * 1024
                    setsockopt(rtpConnFD, SOL_SOCKET, SO_RCVBUF, &rcvBuf, socklen_t(MemoryLayout<Int32>.size))
                    var noDelay: Int32 = 1
                    setsockopt(rtpConnFD, IPPROTO_TCP, TCP_NODELAY, &noDelay, socklen_t(MemoryLayout<Int32>.size))
                    onLog("[+] Đã nhận kết nối RTP-over-TCP (cổng 19000) từ Fold8 (Video H.264 + Audio LPCM 48kHz)!")
                }
            } else if firstLine.hasPrefix("RTSP/1.0 200 OK") {
                if msg.headers.contains("Transport:") && sessionID == nil {
                    for line in msg.headers.components(separatedBy: "\r\n") {
                        if line.lowercased().hasPrefix("session:") {
                            let val = line.dropFirst("session:".count).trimmingCharacters(in: .whitespaces)
                            sessionID = val.components(separatedBy: ";").first?.trimmingCharacters(in: .whitespaces)
                        }
                    }
                    if let p = uibcPort {
                        if !useWifiLAN {
                            _ = runADBCommand(["forward", "tcp:\(p)", "tcp:\(p)"])
                        }
                        if uibc.connect(host: connectHost, port: p) {
                            onLog("[+] Đã kết nối kênh điều khiển chuột/phím UIBC (cổng \(p))!")
                        }
                    }
                    daemonInput.connect(host: connectHost, port: 7240)
                    let sid = sessionID ?? "0"
                    let playReq = "PLAY rtsp://\(listenIP)/wfd1.0/streamid=0 RTSP/1.0\r\nCSeq: \(myCSeq)\r\nSession: \(sid)\r\n\r\n"
                    myCSeq += 1
                    _ = sendAll(fd: rtspFD, bytes: Array(playReq.utf8))
                } else if sessionID != nil && msg.cseq >= 3 {
                    onLog("[+] Bắt đầu phát Video 1080p60 (VideoToolbox) + Âm thanh Stereo 48kHz (CoreAudio) qua Mac!")
                    break
                }
            }
        }

        // Launch dedicated RTSP Keep-Alive thread so 30s session timeout never drops
        startRTSPKeepAliveLoop(initialBuffer: rtspBuf)

        let streamStart = ProcessInfo.processInfo.systemUptime
        var lastStatsTime = streamStart
        var lastBytes = 0
        var lastFrames = 0
        var sentAutoUnlock = false

        while isRunning && rtpConnFD >= 0 {
            let cont = autoreleasepool { () -> Bool in
                guard let lenBytes = recvExact(fd: rtpConnFD, count: 2, isRunning: { [weak self] in self?.isRunning ?? false }) else {
                    return false
                }
                let pktLen = (Int(lenBytes[0]) << 8) | Int(lenBytes[1])
                guard pktLen > 12,
                      let pkt = recvExact(fd: rtpConnFD, count: pktLen, isRunning: { [weak self] in self?.isRunning ?? false }) else {
                    return false
                }
                demuxer.feedRTPPayload(pkt[12..<pkt.count])

                let now = ProcessInfo.processInfo.systemUptime
                if !sentAutoUnlock && (now - streamStart) >= 1.1 {
                    sentAutoUnlock = true
                    DispatchQueue.global(qos: .userInitiated).async { [weak self] in
                        _ = self?.sendDaemonCommand("ENSURE_WFD_AUDIO")
                    }
                    if wfdMode == 2 {
                        onLog("[*] Tự động gửi gói UIBC Touch (960, 540) để mở khóa màn hình chờ Wireless DeX...")
                        sendUnlockTap()
                    }
                }

                if now - lastStatsTime >= 1.0 {
                    let dt = now - lastStatsTime
                    let dBytes = demuxer.totalBytes - lastBytes
                    let dFrames = demuxer.decodedFrames - lastFrames
                    let mbps = (Double(dBytes) * 8.0) / (dt * 1_000_000.0)
                    let curFps = Int(round(Double(dFrames) / dt))
                    lastStatsTime = now
                    lastBytes = demuxer.totalBytes
                    lastFrames = demuxer.decodedFrames
                    let audioState = demuxer.audioPlayer.isMuted ? "Tắt tiếng" : "48kHz Mac"
                    onStatusUpdate(String(format: "DeX %d×%d • %d FPS • %.1f Mbps • %@ • %@", demuxer.streamWidth, demuxer.streamHeight, curFps, mbps, audioState, useWifiLAN ? "Wi-Fi LAN" : "USB WFD"))
                }
                return true
            }
            if !cont { break }
        }
    }
}

// MARK: - iPhone-Mirroring-Style Floating Pop-Up Hover Titlebar (Above Phone Bezel — Never Covers Android Status Bar)

final class PhoneMirrorHoverHeaderView: NSView {
    private let effectView = NSVisualEffectView()

    override init(frame frameRect: NSRect) {
        super.init(frame: frameRect)
        wantsLayer = true
        layer?.cornerRadius = 14.0
        layer?.masksToBounds = true
        layer?.borderWidth = 0.8
        layer?.borderColor = NSColor.white.withAlphaComponent(0.22).cgColor

        effectView.material = .hudWindow
        effectView.blendingMode = .behindWindow
        effectView.state = .active
        effectView.autoresizingMask = [.width, .height]
        effectView.frame = bounds
        addSubview(effectView)
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    override func layout() {
        super.layout()
        effectView.frame = bounds
    }

    override func mouseDown(with event: NSEvent) {
        window?.performDrag(with: event)
    }
}

final class PhoneMirrorHoverRootView: NSView {
    static let topSlotHeight: CGFloat = 34.0

    let hoverHeaderView = PhoneMirrorHoverHeaderView()
    let phoneFrameContainer = NSView()
    private var trackingArea: NSTrackingArea?
    private var isChromeVisible = false
    private var hoverWatchTimer: Timer?
    private var animationToken: Int = 0
    private let headerHeight: CGFloat = 28.0

    override init(frame frameRect: NSRect) {
        super.init(frame: frameRect)
        wantsLayer = true
        layer?.backgroundColor = NSColor.clear.cgColor
        layer?.masksToBounds = false

        // 1. Floating frosted-glass titlebar pill tucked BEHIND the top of the phone frame until hovered
        hoverHeaderView.alphaValue = 0.0
        hoverHeaderView.isHidden = true
        addSubview(hoverHeaderView)

        // 2. Rounded Galaxy Z Fold8 hardware frame strictly below the 34pt top hood (0% overlap with Android status bar!)
        phoneFrameContainer.wantsLayer = true
        phoneFrameContainer.layer?.cornerRadius = 22.0
        phoneFrameContainer.layer?.masksToBounds = true
        phoneFrameContainer.layer?.backgroundColor = NSColor.black.cgColor
        phoneFrameContainer.layer?.borderWidth = 1.0
        phoneFrameContainer.layer?.borderColor = NSColor(calibratedWhite: 0.36, alpha: 0.55).cgColor
        addSubview(phoneFrameContainer)
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    deinit {
        hoverWatchTimer?.invalidate()
        hoverWatchTimer = nil
    }

    func attachPhoneView(_ phoneView: NSView) {
        layoutSubframes()
        phoneView.frame = phoneFrameContainer.bounds
        phoneView.autoresizingMask = [.width, .height]
        phoneFrameContainer.addSubview(phoneView)
    }

    private func layoutSubframes() {
        let topSlot = PhoneMirrorHoverRootView.topSlotHeight
        let phoneH = max(100.0, bounds.height - topSlot)
        phoneFrameContainer.frame = NSRect(x: 0, y: 0, width: bounds.width, height: phoneH)
        // Aligned directly with macOS's native 28pt traffic-light band at the top of the window, 4pt above the phone bezel
        hoverHeaderView.frame = NSRect(x: 2, y: bounds.height - headerHeight - 2.0, width: max(120, bounds.width - 4), height: headerHeight)
    }

    override func layout() {
        super.layout()
        layoutSubframes()
    }

    override func updateTrackingAreas() {
        super.updateTrackingAreas()
        if let existing = trackingArea {
            removeTrackingArea(existing)
        }
        let area = NSTrackingArea(
            rect: bounds,
            options: [.mouseEnteredAndExited, .mouseMoved, .activeAlways, .inVisibleRect],
            owner: self,
            userInfo: nil
        )
        addTrackingArea(area)
        trackingArea = area
    }

    override func viewDidMoveToWindow() {
        super.viewDidMoveToWindow()
        if window != nil {
            setTrafficLightsVisible(false, animated: false)
        } else {
            hoverWatchTimer?.invalidate()
            hoverWatchTimer = nil
        }
    }

    private func trafficLightButtons() -> [NSButton] {
        guard let win = window else { return [] }
        return [
            win.standardWindowButton(.closeButton),
            win.standardWindowButton(.miniaturizeButton),
            win.standardWindowButton(.zoomButton)
        ].compactMap { $0 }
    }

    private func isMouseInHoverZone() -> Bool {
        guard let win = window, win.isVisible else { return false }
        let ptInScreen = NSEvent.mouseLocation
        let frame = win.frame
        guard frame.contains(ptInScreen) else { return false }
        let distFromTop = frame.maxY - ptInScreen.y
        // Trigger when hovering the 34pt space above the phone OR the top 14pt rim of the phone bezel
        let triggerDepth: CGFloat = isChromeVisible ? 52.0 : 48.0
        return distFromTop >= -2.0 && distFromTop <= triggerDepth
    }

    private func animateLayerSlide(layer: CALayer?, fromY: CGFloat, toY: CGFloat, show: Bool) {
        guard let layer = layer else { return }
        layer.removeAnimation(forKey: "samportHoverSlide")
        let fromTransform = CATransform3DMakeTranslation(0, fromY, 0)
        let toTransform = CATransform3DMakeTranslation(0, toY, 0)
        layer.transform = toTransform

        if show {
            let spring = CASpringAnimation(keyPath: "transform")
            spring.fromValue = NSValue(caTransform3D: fromTransform)
            spring.toValue = NSValue(caTransform3D: toTransform)
            spring.mass = 1.0
            spring.stiffness = 340.0
            spring.damping = 25.0
            spring.initialVelocity = 1.8
            spring.duration = spring.settlingDuration
            layer.add(spring, forKey: "samportHoverSlide")
        } else {
            let anim = CABasicAnimation(keyPath: "transform")
            anim.fromValue = NSValue(caTransform3D: fromTransform)
            anim.toValue = NSValue(caTransform3D: toTransform)
            anim.duration = 0.20
            anim.timingFunction = CAMediaTimingFunction(controlPoints: 0.4, 0.0, 0.2, 1.0)
            layer.add(anim, forKey: "samportHoverSlide")
        }
    }

    func setTrafficLightsVisible(_ visible: Bool, animated: Bool) {
        if isChromeVisible == visible && animated { return }
        isChromeVisible = visible
        animationToken += 1
        let token = animationToken
        let buttons = trafficLightButtons()

        if visible {
            hoverHeaderView.isHidden = false
            for btn in buttons {
                btn.wantsLayer = true
                btn.isHidden = false
            }
            window?.invalidateShadow()
            if hoverWatchTimer == nil {
                hoverWatchTimer = Timer.scheduledTimer(withTimeInterval: 0.14, repeats: true) { [weak self] _ in
                    guard let self = self else { return }
                    if !self.isMouseInHoverZone() {
                        self.setTrafficLightsVisible(false, animated: true)
                    }
                }
            }
        } else {
            hoverWatchTimer?.invalidate()
            hoverWatchTimer = nil
        }

        // Pop UPWARD out of the top phone bezel (-20 -> 0) on show, tuck back DOWN (0 -> -20) behind the phone bezel on hide
        let headerTuckedY: CGFloat = -20.0

        if animated {
            animateLayerSlide(
                layer: hoverHeaderView.layer,
                fromY: visible ? headerTuckedY : 0.0,
                toY: visible ? 0.0 : headerTuckedY,
                show: visible
            )
            for btn in buttons {
                // Button slides upward to emerge into the header pill when showing
                let sign: CGFloat = (btn.superview?.isFlipped ?? false) ? 1.0 : -1.0
                let tuckedOffset = sign * 16.0
                animateLayerSlide(
                    layer: btn.layer,
                    fromY: visible ? tuckedOffset : 0.0,
                    toY: visible ? 0.0 : tuckedOffset,
                    show: visible
                )
            }

            NSAnimationContext.runAnimationGroup({ ctx in
                ctx.duration = visible ? 0.22 : 0.18
                ctx.timingFunction = CAMediaTimingFunction(controlPoints: 0.22, 1.0, 0.36, 1.0)
                self.hoverHeaderView.animator().alphaValue = visible ? 1.0 : 0.0
                for btn in buttons {
                    btn.animator().alphaValue = visible ? 1.0 : 0.0
                }
            }, completionHandler: { [weak self] in
                guard let self = self, self.animationToken == token, !self.isChromeVisible else { return }
                self.hoverHeaderView.isHidden = true
                for btn in self.trafficLightButtons() {
                    btn.isHidden = true
                }
                self.window?.invalidateShadow()
            })
        } else {
            hoverHeaderView.layer?.removeAnimation(forKey: "samportHoverSlide")
            hoverHeaderView.layer?.transform = visible ? CATransform3DIdentity : CATransform3DMakeTranslation(0, headerTuckedY, 0)
            hoverHeaderView.alphaValue = visible ? 1.0 : 0.0
            hoverHeaderView.isHidden = !visible
            for btn in buttons {
                btn.wantsLayer = true
                let sign: CGFloat = (btn.superview?.isFlipped ?? false) ? 1.0 : -1.0
                btn.layer?.removeAnimation(forKey: "samportHoverSlide")
                btn.layer?.transform = visible ? CATransform3DIdentity : CATransform3DMakeTranslation(0, sign * 16.0, 0)
                btn.alphaValue = visible ? 1.0 : 0.0
                btn.isHidden = !visible
            }
            window?.invalidateShadow()
        }
    }

    override func mouseMoved(with event: NSEvent) {
        super.mouseMoved(with: event)
        let inZone = isMouseInHoverZone()
        if inZone != isChromeVisible {
            setTrafficLightsVisible(inZone, animated: true)
        }
    }

    override func mouseEntered(with event: NSEvent) {
        super.mouseEntered(with: event)
        if isMouseInHoverZone() {
            setTrafficLightsVisible(true, animated: true)
        }
    }

    override func mouseExited(with event: NSEvent) {
        super.mouseExited(with: event)
        if !isMouseInHoverZone() {
            setTrafficLightsVisible(false, animated: true)
        }
    }
}

// MARK: - Main Controller & Native DeX / Phone Mirror Window

final class AppDelegate: NSObject, NSApplicationDelegate, NSWindowDelegate, NSMenuDelegate, UNUserNotificationCenterDelegate {
    var window: NSWindow!
    var statusLabel: NSTextField!

    var logoImageView: NSImageView?
    var titleLabelField: NSTextField!

    var titlebarFoldPillView: NSView?
    var titlebarFoldCoverBgView: NSView?
    var titlebarFoldInnerBgView: NSView?
    var titlebarFoldCoverLabel: NSTextField?
    var titlebarFoldInnerLabel: NSTextField?

    var toggleButton: NSButton!
    var toggleBgView: NSView!
    var toggleTitleField: NSTextField!

    var dexWindow: NSWindow?
    var dexView: DeXInteractiveView?
    var wfdSession: WFDSinkSession?
    var selectedWfdMode: Int = 2 // Driven by phone's DeX / Mirror toggle (2 = DeX, 0 = Mirror)
    var phoneRemoteReady: Bool = false
    var phonePreferredMode: Int = 2
    var isWaitingForMirrorAuth: Bool = false
    var pendingMirrorAuthToken: String = ""
    var authCancelFlag: Bool = false
    var selectedFoldInnerScreen: Bool = false // false = Cover Screen (1248x1972), true = Inner Screen (2448x1848)
    var phoneLogicalSize = NSSize(width: 1248, height: 1972)
    var activeSerial: String?
    var activeWifiIP: String?
    var phoneApkReachable = false
    var phoneDaemonAlive = false
    var autoProvisionedSerial: String?
    var usbForwardedSerial: String?
    var lastUdpDiscoveryTime: TimeInterval = 0
    var lastContinuityPollTime: TimeInterval = 0
    var refreshTimer: Timer?
    var udpTriggerFD: Int32 = -1
    var lastTriggerTimestamp: TimeInterval = 0
    var isSwitchingTransport = false
    var userInitiatedStop = false
    var lastSyncedPhoneClipboard: String = ""

    // MARK: - Samport Continuity Suite State (Menu Bar, Notifications, Media, Calls, Hotspot, Handoff)
    var statusItem: NSStatusItem?
    var menuHeaderItem: NSMenuItem?
    var menuConnectItem: NSMenuItem?
    var menuNowPlayingItem: NSMenuItem?
    var menuHotspotItem: NSMenuItem?
    var menuDndItem: NSMenuItem?
    var menuProximityLockItem: NSMenuItem?

    var phoneBatteryPercent: Int = -1
    var phoneIsCharging: Bool = false
    var phoneDndActive: Bool = false
    var phoneHotspotActive: Bool = false
    var phoneCallState: Int = 0
    var lastPresentedCallState: Int = 0
    var phoneCallerNumber: String = ""
    var phoneMediaTitle: String = ""
    var phoneMediaArtist: String = ""
    var phoneDeviceName: String = "Samsung Galaxy"
    var phoneIsFoldable: Bool = false

    var proximityAutoLockEnabled: Bool = false
    var hasEverConnectedPhone: Bool = false
    var lastPhoneSeenTimestamp: TimeInterval = 0
    var didTriggerProximityLock: Bool = false
    var recentNotificationTimestamps = [String: TimeInterval]()
    var appIconPNGCache = [String: Data]()
    var lastHandoffUrl: String = ""
    var lastHandoffTimestamp: TimeInterval = 0
    var isConnecting: Bool = false
    var connectGeneration: Int = 0
    var connectProgressText: String = ""
    var lastConnectError: String = ""
    var lastConnectErrorUntil: TimeInterval = 0
    private let daemonRecoveryLock = NSLock()

    var languagePreference: String {
        get { UserDefaults.standard.string(forKey: "SamportLanguage") ?? "auto" }
        set { UserDefaults.standard.set(newValue, forKey: "SamportLanguage") }
    }

    var dexResolutionPreference: String {
        get { UserDefaults.standard.string(forKey: "SamportDeXResolution") ?? "auto" }
        set { UserDefaults.standard.set(newValue, forKey: "SamportDeXResolution") }
    }

    /// Resolves target DeX resolution:
    /// - "auto" (default): inspects physical pixel size of the active Mac display (`NSScreen.backingScaleFactor`).
    ///   On 4K / 5K / 6K & 16" Retina displays (>= 3400px wide or >= 2000px tall), automatically picks 1440p60 QHD
    ///   (exact 2x integer Retina scaling on 5K Studio Display while keeping silky 60 FPS).
    ///   On standard laptops / 1080p monitors, automatically picks 1080p60 for lowest latency & heat.
    func dexResolutionSpec() -> (width: Int, height: Int, fps: Int, shortLabel: String) {
        switch dexResolutionPreference {
        case "1080p": return (1920, 1080, 60, "1080p60")
        case "1440p": return (2560, 1440, 60, "1440p60")
        case "4k":    return (3840, 2160, 30, "4K30")
        default:
            let screen = dexWindow?.screen ?? window?.screen ?? NSScreen.main
            if let sc = screen {
                let scale = max(1.0, sc.backingScaleFactor)
                let pxW = Int(round(sc.frame.width * scale))
                let pxH = Int(round(sc.frame.height * scale))
                if pxW >= 3400 || pxH >= 2000 {
                    return (2560, 1440, 60, "1440p60")
                }
            }
            return (1920, 1080, 60, "1080p60")
        }
    }

    var isVietnameseLocale: Bool {
        let pref = languagePreference
        if pref == "vi" { return true }
        if pref == "en" { return false }
        let first = Locale.preferredLanguages.first?.lowercased() ?? ""
        return first.hasPrefix("vi")
    }

    func tr(_ vi: String, _ en: String) -> String {
        return isVietnameseLocale ? vi : en
    }

    func resourceFilePath(_ filename: String) -> String {
        let bundlePath = Bundle.main.bundlePath
        let sibling = (bundlePath as NSString).deletingLastPathComponent + "/" + filename
        if FileManager.default.fileExists(atPath: sibling) {
            return sibling
        }
        if let resDir = Bundle.main.resourcePath {
            let bundled = resDir + "/" + filename
            if FileManager.default.fileExists(atPath: bundled) {
                return bundled
            }
        }
        return "/Users/lechaukha12/Documents/Codex/2026-11-29/t-i/outputs/" + filename
    }

    func controllerScriptPath() -> String {
        return resourceFilePath("fold8-dex.py")
    }

    func apkFilePath() -> String {
        let samport = resourceFilePath("Samport.apk")
        if FileManager.default.fileExists(atPath: samport) {
            return samport
        }
        return resourceFilePath("Fold8DeX.apk")
    }

    func appLogoImage() -> NSImage? {
        let icns = resourceFilePath("AppIcon.icns")
        if FileManager.default.fileExists(atPath: icns), let img = NSImage(contentsOfFile: icns) {
            return img
        }
        let png = "/Users/lechaukha12/Documents/Codex/2026-11-29/t-i/work/samport-icon-clean.png"
        if FileManager.default.fileExists(atPath: png), let img = NSImage(contentsOfFile: png) {
            return img
        }
        return nil
    }

    func daemonJarPath() -> String {
        return resourceFilePath("fold8-dex-daemon.jar")
    }

    func adbBinaryPath() -> String {
        if FileManager.default.isExecutableFile(atPath: "/opt/homebrew/bin/adb") {
            return "/opt/homebrew/bin/adb"
        }
        return "/usr/local/bin/adb"
    }

    /// Fast (<15ms) check for whether the phone is physically plugged into the Mac via a USB-C cable.
    /// Returns the USB serial (e.g. "R5GLA2F191A") if a physical USB device is connected, or nil if wireless-only.
    func detectPhysicalUSBCableSerial() -> String? {
        let proc = Process()
        proc.executableURL = URL(fileURLWithPath: adbBinaryPath())
        proc.arguments = ["devices"]
        let pipe = Pipe()
        proc.standardOutput = pipe
        proc.standardError = pipe
        do {
            try proc.run()
            proc.waitUntilExit()
            let data = pipe.fileHandleForReading.readDataToEndOfFile()
            let out = String(data: data, encoding: .utf8) ?? ""
            for line in out.components(separatedBy: "\n").dropFirst() {
                let trimmed = line.trimmingCharacters(in: .whitespacesAndNewlines)
                if trimmed.isEmpty { continue }
                let parts = trimmed.components(separatedBy: .whitespaces).filter { !$0.isEmpty }
                if parts.count >= 2 && parts[1] == "device" && !parts[0].contains(":") {
                    return parts[0]
                }
            }
        } catch {}
        return nil
    }

    func runADB(_ args: [String]) -> String {
        let proc = Process()
        proc.executableURL = URL(fileURLWithPath: adbBinaryPath())
        var fullArgs = [String]()
        if let s = activeSerial, !s.isEmpty {
            fullArgs.append(contentsOf: ["-s", s])
        }
        fullArgs.append(contentsOf: args)
        proc.arguments = fullArgs
        let pipe = Pipe()
        proc.standardOutput = pipe
        proc.standardError = pipe
        do {
            try proc.run()
            proc.waitUntilExit()
            let data = pipe.fileHandleForReading.readDataToEndOfFile()
            return String(data: data, encoding: .utf8) ?? ""
        } catch {
            return error.localizedDescription
        }
    }

    func getLocalBroadcastAddresses() -> [String] {
        var result = ["255.255.255.255"]
        var ifaddr: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&ifaddr) == 0, let first = ifaddr else { return result }
        defer { freeifaddrs(ifaddr) }
        var ptr: UnsafeMutablePointer<ifaddrs>? = first
        while let cur = ptr {
            let flags = Int32(cur.pointee.ifa_flags)
            if (flags & IFF_UP) != 0, (flags & IFF_BROADCAST) != 0, (flags & IFF_LOOPBACK) == 0,
               let dst = cur.pointee.ifa_dstaddr, dst.pointee.sa_family == sa_family_t(AF_INET) {
                var hostBuf = [CChar](repeating: 0, count: Int(NI_MAXHOST))
                if getnameinfo(dst, socklen_t(dst.pointee.sa_len), &hostBuf, socklen_t(hostBuf.count), nil, 0, NI_NUMERICHOST) == 0 {
                    let bcast = String(cString: hostBuf)
                    if !bcast.isEmpty && !result.contains(bcast) {
                        result.insert(bcast, at: 0)
                    }
                }
            }
            ptr = cur.pointee.ifa_next
        }
        return result
    }

    func sendUDPRequestToPhoneAPK(phoneIP: String, message: String, timeoutMs: Int = 5500) -> String? {
        let fd = socket(AF_INET, SOCK_DGRAM, 0)
        guard fd >= 0 else { return nil }
        defer { close(fd) }
        var tv = timeval(tv_sec: timeoutMs / 1000, tv_usec: Int32((timeoutMs % 1000) * 1000))
        setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, socklen_t(MemoryLayout<timeval>.size))

        var addr = sockaddr_in()
        addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        addr.sin_family = sa_family_t(AF_INET)
        addr.sin_port = UInt16(7238).bigEndian
        guard inet_pton(AF_INET, phoneIP, &addr.sin_addr) == 1 else { return nil }

        guard let bytes = sealUDPMessage(message) else { return nil }
        bytes.withUnsafeBytes { raw in
            guard let base = raw.baseAddress else { return }
            withUnsafePointer(to: &addr) {
                $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { sa in
                    _ = sendto(fd, base, bytes.count, 0, sa, socklen_t(MemoryLayout<sockaddr_in>.size))
                }
            }
        }
        var buf = [UInt8](repeating: 0, count: 65535)
        var src = sockaddr_in()
        var srcLen = socklen_t(MemoryLayout<sockaddr_in>.size)
        let n = withUnsafeMutablePointer(to: &src) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { sa in
                recvfrom(fd, &buf, buf.count, 0, sa, &srcLen)
            }
        }
        guard n > 0 else { return nil }
        return openUDPReply(Array(buf[0..<n]))
    }

    func sendUDPToPhoneAPK(phoneIP: String, message: String) {
        let fd = socket(AF_INET, SOCK_DGRAM, 0)
        guard fd >= 0 else { return }
        defer { close(fd) }
        var yes: Int32 = 1
        setsockopt(fd, SOL_SOCKET, SO_BROADCAST, &yes, socklen_t(MemoryLayout<Int32>.size))

        var targets = getLocalBroadcastAddresses()
        if !phoneIP.isEmpty && phoneIP != "127.0.0.1" && !targets.contains(phoneIP) {
            targets.insert(phoneIP, at: 0)
        }

        guard let bytes = sealUDPMessage(message) else { return }
        for host in targets {
            var addr = sockaddr_in()
            addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
            addr.sin_family = sa_family_t(AF_INET)
            addr.sin_port = UInt16(7238).bigEndian
            guard inet_pton(AF_INET, host, &addr.sin_addr) == 1 else { continue }
            bytes.withUnsafeBytes { raw in
                guard let base = raw.baseAddress else { return }
                withUnsafePointer(to: &addr) {
                    $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { sa in
                        _ = sendto(fd, base, bytes.count, 0, sa, socklen_t(MemoryLayout<sockaddr_in>.size))
                    }
                }
            }
        }
    }

    func probePhoneAPKOverUDP() -> (ip: String, hasPerm: Bool, daemonAlive: Bool, ready: Bool, mode: Int)? {
        let fd = socket(AF_INET, SOCK_DGRAM, 0)
        guard fd >= 0 else { return nil }
        defer { close(fd) }
        var yes: Int32 = 1
        setsockopt(fd, SOL_SOCKET, SO_BROADCAST, &yes, socklen_t(MemoryLayout<Int32>.size))
        var tv = timeval(tv_sec: 0, tv_usec: 350_000)
        setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, socklen_t(MemoryLayout<timeval>.size))

        var targets = getLocalBroadcastAddresses()
        if let ip = activeWifiIP, !ip.isEmpty, !targets.contains(ip) {
            targets.insert(ip, at: 0)
        }
        guard let msg = sealUDPMessage("MAC_DISCOVER") else { return nil }
        for host in targets {
            var addr = sockaddr_in()
            addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
            addr.sin_family = sa_family_t(AF_INET)
            addr.sin_port = UInt16(7238).bigEndian
            guard inet_pton(AF_INET, host, &addr.sin_addr) == 1 else { continue }
            msg.withUnsafeBytes { raw in
                guard let base = raw.baseAddress else { return }
                withUnsafePointer(to: &addr) {
                    $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { sa in
                        _ = sendto(fd, base, msg.count, 0, sa, socklen_t(MemoryLayout<sockaddr_in>.size))
                    }
                }
            }
        }

        var buf = [UInt8](repeating: 0, count: 65535)
        var srcAddr = sockaddr_in()
        var srcLen = socklen_t(MemoryLayout<sockaddr_in>.size)
        let n = withUnsafeMutablePointer(to: &srcAddr) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { sa in
                recvfrom(fd, &buf, buf.count, 0, sa, &srcLen)
            }
        }
        guard n > 0 else { return nil }
        let reply = openUDPReply(Array(buf[0..<n])) ?? ""
        guard reply.hasPrefix("FOLD8_APK_HERE:") else { return nil }
        let parts = reply.components(separatedBy: ":")
        guard parts.count >= 4 else { return nil }
        let ip = parts[1]
        let hasPerm = (parts[2] == "1")
        let daemonAlive = (parts[3] == "1")
        let ready = (parts.count >= 6) ? (parts[5] == "1") : false
        let mode = (parts.count >= 7) ? ((parts[6] == "0") ? 0 : 2) : 2
        return (ip, hasPerm, daemonAlive, ready, mode)
    }

    func startMacUdpTriggerListener() {
        let fd = socket(AF_INET, SOCK_DGRAM, 0)
        guard fd >= 0 else { return }
        var yes: Int32 = 1
        setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &yes, socklen_t(MemoryLayout<Int32>.size))
        setsockopt(fd, SOL_SOCKET, SO_REUSEPORT, &yes, socklen_t(MemoryLayout<Int32>.size))

        var addr = sockaddr_in()
        addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        addr.sin_family = sa_family_t(AF_INET)
        addr.sin_port = UInt16(7237).bigEndian
        addr.sin_addr.s_addr = INADDR_ANY.bigEndian

        let bindRes = withUnsafePointer(to: &addr) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                Darwin.bind(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        guard bindRes == 0 else {
            close(fd)
            return
        }
        self.udpTriggerFD = fd

        let t = Thread { [weak self] in
            var buf = [UInt8](repeating: 0, count: 65535)
            var lastRejectLog: TimeInterval = 0
            while let self = self, self.udpTriggerFD >= 0 {
                autoreleasepool {
                    var src = sockaddr_in()
                    var srcLen = socklen_t(MemoryLayout<sockaddr_in>.size)
                    let n = withUnsafeMutablePointer(to: &src) {
                        $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { sa in
                            recvfrom(self.udpTriggerFD, &buf, buf.count, 0, sa, &srcLen)
                        }
                    }
                    if n > 0 {
                        // Only sealed messages from a paired phone are accepted (see SamportCrypto.java).
                        let msg: String
                        switch openUDPMessage(Array(buf[0..<n]), direction: udpDirectionToDesktop) {
                        case .message(let m):
                            msg = m.trimmingCharacters(in: .whitespacesAndNewlines)
                        case .duplicate:
                            return
                        case .invalid:
                            let nowUp = ProcessInfo.processInfo.systemUptime
                            if nowUp - lastRejectLog > 10 {
                                lastRejectLog = nowUp
                                SamportLogger.shared.log("SECURITY", "Ignored unauthenticated UDP message on :7237")
                            }
                            return
                        }
                        if msg.hasPrefix("FOLD8_QUERY_USB") {
                            let hasUsb = (self.detectPhysicalUSBCableSerial() != nil)
                            guard let replyBytes = sealUDPMessage("MAC_USB_STATUS:\(hasUsb ? 1 : 0)", direction: udpDirectionToPhone) else { return }
                            replyBytes.withUnsafeBytes { raw in
                                guard let base = raw.baseAddress else { return }
                                withUnsafePointer(to: &src) {
                                    $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { sa in
                                        _ = sendto(self.udpTriggerFD, base, replyBytes.count, 0, sa, srcLen)
                                    }
                                }
                            }
                        } else {
                            self.handleIncomingPhoneUDP(msg)
                        }
                    }
                }
            }
        }
        t.name = "Fold8MacUDPTriggerListener"
        t.qualityOfService = .userInteractive
        t.start()
    }

    private func handleIncomingPhoneUDP(_ msg: String) {
        let now = ProcessInfo.processInfo.systemUptime
        // Passive-phone model: phone NEVER proactively initiates a remote session on Mac.
        // We only record phone IP from discovery/ready beacons and honor Stop/Disconnect signals.
        if msg.hasPrefix("FOLD8_WFD_USB_READY:") || msg.hasPrefix("FOLD8_WFD_READY:") {
            let parts = msg.components(separatedBy: ":")
            if parts.count >= 2 && !parts[1].isEmpty {
                let ip = parts[1]
                DispatchQueue.main.async { [weak self] in
                    self?.activeWifiIP = ip
                    self?.pollContinuityState()
                }
            }
            SamportLogger.shared.log("UDP", "Ignored unsolicited remote trigger from phone (passive model): \(msg)")
        } else if msg.hasPrefix("FOLD8_NEED_BOOTSTRAP:") || msg.hasPrefix("FOLD8_NEED_DAEMON_BOOTSTRAP:") {
            guard now - lastTriggerTimestamp > 2.5 else { return }
            lastTriggerTimestamp = now
            let parts = msg.components(separatedBy: ":")
            guard parts.count >= 3 else { return }
            let ip = parts[1]
            let port = Int(parts[2]) ?? 0
            // R2 guard: never run an unsolicited background bootstrap while a remote session or Connect attempt is active!
            var busy = false
            DispatchQueue.main.sync {
                busy = (self.wfdSession != nil || self.isConnecting)
            }
            if busy {
                SamportLogger.shared.log("BOOTSTRAP", "Ignored UDP bootstrap (\(ip):\(port)) while session/Connect is active")
                return
            }
            SamportLogger.shared.log("BOOTSTRAP", "Phone requested passive wireless daemon bootstrap (\(ip):\(port))")
            DispatchQueue.global(qos: .userInitiated).async { [weak self] in
                _ = self?.bootstrapAfterRebootAndStartDeX(phoneIP: ip, tlsPort: port)
            }
        } else if msg.hasPrefix("FOLD8_STOP_DEX:") || msg.hasPrefix("FOLD8_WFD_STOPPED") {
            guard now - lastTriggerTimestamp > 0.6 else { return }
            lastTriggerTimestamp = now
            SamportLogger.shared.log("SESSION", "Received remote stop signal from phone: \(msg)")
            DispatchQueue.main.async { [weak self] in
                guard let self = self else { return }
                self.userInitiatedStop = true
                self.authCancelFlag = true
                self.isWaitingForMirrorAuth = false
                self.pendingMirrorAuthToken = ""
                let s = self.wfdSession
                self.wfdSession = nil
                s?.stop()
                self.closeDeXWindowSafely()
                self.updateToggleUI()
                self.showControlWindowAfterRemoteEnded()
            }
        } else if msg.hasPrefix("FOLD8_NOTIF:") {
            let payload = String(msg.dropFirst("FOLD8_NOTIF:".count))
            DispatchQueue.main.async { [weak self] in
                self?.processIncomingPhoneNotification(payload: payload)
            }
        } else if msg.hasPrefix("FOLD8_HANDOFF_URL:") {
            let b64 = String(msg.dropFirst("FOLD8_HANDOFF_URL:".count))
            DispatchQueue.main.async { [weak self] in
                self?.processIncomingHandoffUrl(b64Url: b64)
            }
        }
    }

    @discardableResult
    private func bootstrapAfterRebootAndStartDeX(phoneIP: String, tlsPort: Int) -> Bool {
        daemonRecoveryLock.lock()
        defer { daemonRecoveryLock.unlock() }

        // R2 guard: verify daemon health BEFORE touching ADB or restarting!
        if let pong = sendDaemonCommandToHost(host: phoneIP, cmd: "PING"), pong.hasPrefix("PONG") {
            SamportLogger.shared.log("BOOTSTRAP", "Daemon already healthy at \(phoneIP):7240 -> skipping restart")
            _ = sendUDPRequestToPhoneAPK(phoneIP: phoneIP, message: "MAC_SYNC_CONFIG", timeoutMs: 1500)
            DispatchQueue.main.async { [weak self] in
                self?.activeWifiIP = phoneIP
                self?.phoneDaemonAlive = true
                self?.updateToggleUI()
            }
            return true
        }

        var targetPort = tlsPort
        if targetPort <= 0 {
            targetPort = discoverBonjourAdbTlsPort(forIP: phoneIP)
        }
        var daemonBootstrapped = false
        if targetPort > 0 {
            let target = "\(phoneIP):\(targetPort)"
            let prevSerial = activeSerial
            activeSerial = nil
            var connOut = runADB(["connect", target])
            if !connOut.lowercased().contains("connected to") {
                // macOS sleep/Wi-Fi roaming can leave the background adb server with a stale route ("No route to host").
                // Restart the adb server once and retry immediately.
                _ = runADB(["kill-server"])
                Thread.sleep(forTimeInterval: 0.35)
                connOut = runADB(["connect", target])
            }
            if connOut.lowercased().contains("connected to") {
                activeSerial = target
                ensurePhoneDaemonRunningLocked(forceReplaceBinary: false)
                _ = runADB(["shell", "settings", "put", "global", "adb_wifi_enabled", "0"])
                _ = runADB(["disconnect", target])
                daemonBootstrapped = true
            }
            activeSerial = prevSerial
        }
        if !daemonBootstrapped {
            if let pong = sendDaemonCommandToHost(host: phoneIP, cmd: "PING"), pong.hasPrefix("PONG") {
                daemonBootstrapped = true
            }
        }
        if daemonBootstrapped {
            _ = sendUDPRequestToPhoneAPK(phoneIP: phoneIP, message: "MAC_SYNC_CONFIG", timeoutMs: 1800)
        }
        DispatchQueue.main.async { [weak self] in
            guard let self = self else { return }
            self.activeWifiIP = phoneIP
            self.phoneDaemonAlive = daemonBootstrapped
            SamportLogger.shared.log("BOOTSTRAP", "Passive daemon bootstrap finished (ok=\(daemonBootstrapped))")
            self.pollContinuityState()
            self.updateToggleUI()
        }
        return daemonBootstrapped
    }

    private func recoverPhoneDaemonIfNeeded(useWifi: Bool, usbSerial: String?, wifiIP: String) -> Bool {
        if !useWifi, let serial = usbSerial, !serial.isEmpty {
            daemonRecoveryLock.lock()
            defer { daemonRecoveryLock.unlock() }
            // Re-check PONG inside lock in case another worker just finished starting it
            _ = runADB(["forward", "tcp:7240", "tcp:7240"])
            if let pong = sendDaemonCommandToHost(host: "127.0.0.1", cmd: "PING"), pong.hasPrefix("PONG") {
                return true
            }
            SamportLogger.shared.log("RECOVERY", "Daemon unreachable over USB (\(serial)) -> starting single-instance daemon")
            activeSerial = serial
            ensurePhoneDaemonRunningLocked(forceReplaceBinary: false)
            _ = runADB(["forward", "tcp:7240", "tcp:7240"])
            usbForwardedSerial = serial
            if !wifiIP.isEmpty {
                _ = sendUDPRequestToPhoneAPK(phoneIP: wifiIP, message: "MAC_SYNC_CONFIG", timeoutMs: 1500)
            }
            for _ in 0..<8 {
                if let pong = sendDaemonCommandToHost(host: "127.0.0.1", cmd: "PING"), pong.hasPrefix("PONG") {
                    SamportLogger.shared.log("RECOVERY", "USB daemon recovery succeeded (PONG received)")
                    return true
                }
                Thread.sleep(forTimeInterval: 0.25)
            }
            return false
        }

        if useWifi && !wifiIP.isEmpty {
            SamportLogger.shared.log("RECOVERY", "Daemon unreachable over Wi-Fi (\(wifiIP)) -> requesting passive wireless bootstrap")
            if let bootResp = sendUDPRequestToPhoneAPK(phoneIP: wifiIP, message: "MAC_REQUEST_BOOTSTRAP", timeoutMs: 6000) {
                SamportLogger.shared.log("RECOVERY", "Phone bootstrap response: \(bootResp)")
                if bootResp.hasPrefix("OK:DAEMON_ALREADY_ALIVE") {
                    return true
                }
                if bootResp.hasPrefix("OK:BOOTSTRAP:") {
                    let parts = bootResp.components(separatedBy: ":")
                    let bIP = (parts.count >= 3 && !parts[2].isEmpty) ? parts[2] : wifiIP
                    let bPort = (parts.count >= 4) ? (Int(parts[3]) ?? 0) : 0
                    if bootstrapAfterRebootAndStartDeX(phoneIP: bIP, tlsPort: bPort) {
                        for _ in 0..<6 {
                            if let pong = sendDaemonCommandToHost(host: bIP, cmd: "PING"), pong.hasPrefix("PONG") {
                                return true
                            }
                            Thread.sleep(forTimeInterval: 0.25)
                        }
                    }
                }
            }
        }
        return false
    }

    private func discoverBonjourAdbTlsPort(forIP phoneIP: String) -> Int {
        let proc = Process()
        proc.executableURL = URL(fileURLWithPath: "/bin/sh")
        proc.arguments = ["-c", " (dns-sd -Z _adb-tls-connect._tcp local. 2>/dev/null & pid=$!; sleep 1.2; kill $pid 2>/dev/null) "]
        let pipe = Pipe()
        proc.standardOutput = pipe
        proc.standardError = pipe
        do {
            try proc.run()
            proc.waitUntilExit()
            let out = String(data: pipe.fileHandleForReading.readDataToEndOfFile(), encoding: .utf8) ?? ""
            for line in out.components(separatedBy: "\n") {
                if line.contains("SRV"),
                   let range = line.range(of: #"\b([1-9]\d{3,4})\b"#, options: .regularExpression),
                   let p = Int(line[range]), p > 1024 {
                    return p
                }
            }
        } catch {}
        return 0
    }

    private func localFileSHA256(_ path: String) -> String {
        let proc = Process()
        proc.executableURL = URL(fileURLWithPath: "/usr/bin/shasum")
        proc.arguments = ["-a", "256", path]
        let pipe = Pipe()
        proc.standardOutput = pipe
        proc.standardError = Pipe()
        do {
            try proc.run()
            proc.waitUntilExit()
            let out = String(data: pipe.fileHandleForReading.readDataToEndOfFile(), encoding: .utf8) ?? ""
            return out.components(separatedBy: .whitespaces).first?.lowercased() ?? ""
        } catch {
            return ""
        }
    }

    /// Ensures Fold8DeXDaemon is running on the current ADB target.
    /// R2 fix: strictly distinguishes ensure-running vs replace-binary:
    /// - Checks whether daemon is ALREADY running on the device first.
    /// - If already running and (!forceReplaceBinary || remote JAR SHA-256 matches local JAR): NEVER runs pkill!
    /// Installs this Mac's pairing key on the phone over ADB, in a directory only the shell user can read.
    /// The daemon reloads keys on every authentication, so this also works while it is running.
    private func pushPairingKeyToPhone() {
        guard let key = loadOrCreatePairingKey() else {
            SamportLogger.shared.log("PAIRING", "Could not create the local pairing key")
            return
        }
        let keyId = pairingKeyIdentifier(key)
        let remote = "\(phonePairingKeysDir)/\(keyId).key"
        _ = runADB(["shell", "mkdir -p \(phonePairingKeysDir) && chmod 700 \(phonePairingKeysDir)"])
        _ = runADB(["push", pairingKeyFileURL().path, remote])
        _ = runADB(["shell", "chmod 600 \(remote)"])
        // Also give the key to the Samport APK for sealed UDP messages. PairingReceiver is protected
        // by android.permission.DUMP, which only the shell user (ADB) holds.
        let keyHex = key.map { String(format: "%02x", $0) }.joined()
        _ = runADB(["shell", "am", "broadcast", "-n", "com.fold8.dex/.PairingReceiver",
                    "-a", "com.fold8.dex.ADD_PAIRING_KEY", "-f", "0x20", "--es", "key", keyHex])
        SamportLogger.shared.log("PAIRING", "Installed pairing key \(keyId.prefix(8)) on phone")
    }

    private func ensurePhoneDaemonRunningLocked(forceReplaceBinary: Bool) {
        pushPairingKeyToPhone()
        let jar = daemonJarPath()
        guard FileManager.default.fileExists(atPath: jar) else { return }

        let psOut = runADB(["shell", "ps -ef 2>/dev/null | grep '[F]old8DeXDaemon' || true"]).trimmingCharacters(in: .whitespacesAndNewlines)
        let isRunningOnPhone = !psOut.isEmpty
        let localSha = localFileSHA256(jar)
        let remoteSha = runADB(["shell", "sha256sum /data/local/tmp/fold8-dex-daemon.jar 2>/dev/null | awk '{print $1}'"]).trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let jarMatches = !localSha.isEmpty && (localSha == remoteSha)

        if isRunningOnPhone && (!forceReplaceBinary || jarMatches) {
            SamportLogger.shared.log("DAEMON", "Fold8DeXDaemon already running with matching/valid binary -> skipping pkill/restart")
            return
        }

        if !jarMatches {
            _ = runADB(["push", jar, "/data/local/tmp/fold8-dex-daemon.jar"])
        }
        if isRunningOnPhone {
            SamportLogger.shared.log("DAEMON", "Replacing outdated Fold8DeXDaemon binary (remote=\(remoteSha.prefix(8)), local=\(localSha.prefix(8)))")
            _ = runADB(["shell", "pkill -f '^app_process.*Fold8DeXDaemon' >/dev/null 2>&1 || true"])
            Thread.sleep(forTimeInterval: 0.3)
        }
        let startCmd = "nohup setsid app_process -Djava.class.path=/data/local/tmp/fold8-dex-daemon.jar /data/local/tmp com.fold8.dex.Fold8DeXDaemon >/dev/null 2>&1 < /dev/null &"
        _ = runADB(["shell", startCmd])
        Thread.sleep(forTimeInterval: 0.45)
    }

    func ensurePhoneDaemonRunning() {
        daemonRecoveryLock.lock()
        defer { daemonRecoveryLock.unlock() }
        ensurePhoneDaemonRunningLocked(forceReplaceBinary: false)
    }

    func provisionPhoneAppAndDaemon(launchOnPhone: Bool) {
        daemonRecoveryLock.lock()
        defer { daemonRecoveryLock.unlock() }
        var sessionActive = false
        DispatchQueue.main.sync { sessionActive = (self.wfdSession != nil) }
        if sessionActive {
            SamportLogger.shared.log("PROVISION", "Skipped background USB provisioning while WFD session is active")
            return
        }
        let apk = apkFilePath()
        guard FileManager.default.fileExists(atPath: apk) else { return }
        _ = runADB(["install", "-r", apk])
        _ = runADB(["shell", "pm", "grant", "com.fold8.dex", "android.permission.WRITE_SECURE_SETTINGS"])
        _ = runADB(["shell", "pm", "grant", "com.fold8.dex", "android.permission.POST_NOTIFICATIONS"])
        _ = runADB(["shell", "dumpsys", "deviceidle", "whitelist", "+com.fold8.dex"])
        _ = runADB(["shell", "settings", "put", "global", "adb_allowed_connection_time", "0"])
        ensurePhoneDaemonRunningLocked(forceReplaceBinary: true)
        if launchOnPhone {
            _ = runADB(["shell", "am", "start", "-n", "com.fold8.dex/.MainActivity"])
        }
        refreshStatus()
    }

    func applicationDidFinishLaunching(_ notification: Notification) {
        NSApp.setActivationPolicy(.regular)
        if let logo = appLogoImage() {
            NSApp.applicationIconImage = logo
        }
        buildWindow()
        buildMenuBarStatusItem()
        setupNativeNotifications()
        startMacUdpTriggerListener()
        refreshStatus()
        pollContinuityState()
        refreshTimer = Timer.scheduledTimer(withTimeInterval: 3.0, repeats: true) { [weak self] _ in
            guard let self = self else { return }
            if self.wfdSession == nil {
                self.refreshStatus()
            } else {
                self.checkActiveSessionTransportSwitch()
            }
            // Adaptive Zero-Drain Continuity Polling:
            // - Idle (no active mirror, no proximity auto-lock): poll only once every 30s so phone Wi-Fi sleeps deeply in Doze.
            //   (Real-time notifications & Share-to-Mac links still arrive instantaneously via UDP push on :7237.)
            // - Active streaming: poll once every 6s.
            // - Proximity Auto-Lock enabled: poll once every 8s.
            let now = ProcessInfo.processInfo.systemUptime
            let interval: TimeInterval = (self.wfdSession != nil) ? 6.0 : (self.proximityAutoLockEnabled ? 8.0 : 30.0)
            if (now - self.lastContinuityPollTime) >= interval {
                self.lastContinuityPollTime = now
                self.pollContinuityState()
            }
        }
        NSApp.activate(ignoringOtherApps: true)
    }

    private func phoneMirrorWindowSize(for logicalSize: NSSize) -> NSSize {
        let w = max(100.0, logicalSize.width)
        let h = max(100.0, logicalSize.height)
        let aspect = w / h
        let topSlot = PhoneMirrorHoverRootView.topSlotHeight
        if aspect < 0.85 {
            // Portrait (Folded cover screen 1248x1972 or rotated inner screen)
            let targetH: CGFloat = 740.0
            return NSSize(width: round(targetH * aspect), height: targetH + topSlot)
        } else if aspect > 1.15 {
            // Landscape (Unfolded inner screen 2448x1848 or rotated cover screen)
            let targetW: CGFloat = 860.0
            return NSSize(width: targetW, height: round(targetW / aspect) + topSlot)
        } else {
            let targetH: CGFloat = 720.0
            return NSSize(width: round(targetH * aspect), height: targetH + topSlot)
        }
    }

    func windowWillResize(_ sender: NSWindow, to frameSize: NSSize) -> NSSize {
        guard sender == dexWindow, wfdSession?.wfdMode == 0 else { return frameSize }
        let topSlot = PhoneMirrorHoverRootView.topSlotHeight
        let aspect = max(0.2, phoneLogicalSize.width / max(1.0, phoneLogicalSize.height))
        let phoneH = max(320.0, frameSize.height - topSlot)
        let lockedW = max(280.0, round(phoneH * aspect))
        return NSSize(width: lockedW, height: round(lockedW / aspect) + topSlot)
    }

    private func pollAndApplyPhoneDisplaySize() {
        guard let active = wfdSession, active.isRunning, active.wfdMode == 0 else { return }
        guard let resp = sendDaemonCommandSync("GET_PHONE_DISPLAY_SIZE"),
              resp.hasPrefix("DISPLAY_SIZE:") else { return }
        let dims = String(resp.dropFirst("DISPLAY_SIZE:".count)).components(separatedBy: "x")
        guard dims.count == 2,
              let pw = Double(dims[0]), let ph = Double(dims[1]),
              pw >= 400, ph >= 400 else { return }
        let newSize = NSSize(width: pw, height: ph)
        DispatchQueue.main.async { [weak self] in
            guard let self = self else { return }
            let changed = abs(self.phoneLogicalSize.width - newSize.width) > 2.0 ||
                          abs(self.phoneLogicalSize.height - newSize.height) > 2.0
            self.phoneLogicalSize = newSize
            let isInnerNow = (max(newSize.width, newSize.height) > 2100.0 && min(newSize.width, newSize.height) > 1600.0)
            if self.selectedFoldInnerScreen != isInnerNow {
                self.selectedFoldInnerScreen = isInnerNow
                self.updateToggleUI()
            }
            if let v = self.dexView, v.isPhoneMirrorMode {
                if abs(v.phoneDisplayWidth - newSize.width) > 1.0 || abs(v.phoneDisplayHeight - newSize.height) > 1.0 {
                    v.phoneDisplayWidth = newSize.width
                    v.phoneDisplayHeight = newSize.height
                    v.needsLayout = true
                    v.layoutSubtreeIfNeeded()
                }
            }
            if changed, let win = self.dexWindow, self.wfdSession?.wfdMode == 0 {
                let ideal = self.phoneMirrorWindowSize(for: newSize)
                let curFrame = win.frame
                win.setContentSize(ideal)
                let newFrame = win.frame
                let nx = curFrame.midX - (newFrame.width / 2.0)
                let ny = curFrame.midY - (newFrame.height / 2.0)
                win.setFrameOrigin(NSPoint(x: nx, y: ny))
            }
        }
    }

    private func checkActiveSessionTransportSwitch() {
        guard !isSwitchingTransport, let curSession = wfdSession, curSession.isRunning else { return }
        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            guard let self = self, !self.isSwitchingTransport, let active = self.wfdSession, active.isRunning else { return }
            let usbSerial = self.detectPhysicalUSBCableSerial()
            if active.useWifiLAN, active.wfdMode == 2, let serial = usbSerial {
                // USB-C cable was plugged in while running DeX wirelessly -> switch immediately to wired USB-C
                DispatchQueue.main.async {
                    guard !self.isSwitchingTransport, let s = self.wfdSession, s.useWifiLAN, s.wfdMode == 2 else { return }
                    self.isSwitchingTransport = true
                    self.activeSerial = serial
                    SamportLogger.shared.log("TRANSPORT", "USB-C plugged in mid-DeX -> switching to wired USB-C")
                    self.statusLabel.stringValue = self.tr("Đang chuyển sang Có dây USB-C...", "Switching to USB-C Wired...")
                    self.openDeXDisplayWindow(useWifiLAN: false, phoneIP: "127.0.0.1", fps: 60, alreadyTriggeredOnPhone: false)
                    self.isSwitchingTransport = false
                }
                return
            }
            if active.wfdMode == 0 {
                self.pollAndApplyPhoneDisplaySize()
            }
        }
    }

    func applicationWillTerminate(_ notification: Notification) {
        if udpTriggerFD >= 0 {
            close(udpTriggerFD)
            udpTriggerFD = -1
        }
        wfdSession?.stop()
        _ = runController(["cleanup", "--json"])
    }

    func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool {
        // Keep Samport Continuity Suite active in the macOS Menu Bar even when windows are closed
        return false
    }

    func applicationShouldHandleReopen(_ sender: NSApplication, hasVisibleWindows flag: Bool) -> Bool {
        if let dWin = dexWindow {
            dWin.makeKeyAndOrderFront(nil)
            return true
        }
        if !flag {
            window?.makeKeyAndOrderFront(nil)
        }
        return true
    }

    private func showControlWindowAfterRemoteEnded() {
        DispatchQueue.main.async { [weak self] in
            guard let self = self else { return }
            if self.wfdSession == nil && self.dexWindow == nil && !self.isSwitchingTransport {
                self.window?.makeKeyAndOrderFront(nil)
                NSApp.activate(ignoringOtherApps: true)
            }
        }
    }

    func buildWindow() {
        let rect = NSRect(x: 0, y: 0, width: 300, height: 292)
        window = NSWindow(
            contentRect: rect,
            styleMask: [.titled, .closable, .miniaturizable, .fullSizeContentView],
            backing: .buffered,
            defer: false
        )
        window.isReleasedWhenClosed = false
        window.title = "Samport"
        window.titlebarAppearsTransparent = true
        window.titleVisibility = .hidden
        window.isMovableByWindowBackground = true
        window.backgroundColor = NSColor(calibratedRed: 7.0/255.0, green: 11.0/255.0, blue: 42.0/255.0, alpha: 1.0)
        window.center()

        guard let content = window.contentView else { return }
        let activeBlue = NSColor(calibratedRed: 37.0/255.0, green: 99.0/255.0, blue: 235.0/255.0, alpha: 1.0).cgColor

        if let logo = appLogoImage() {
            let iconView = NSImageView(frame: NSRect(x: (rect.width - 76) / 2, y: 180, width: 76, height: 76))
            iconView.image = logo
            iconView.imageScaling = .scaleProportionallyUpOrDown
            content.addSubview(iconView)
            self.logoImageView = iconView
        }

        let titleLabel = NSTextField(labelWithString: "Samport")
        titleLabel.font = NSFont.systemFont(ofSize: 22, weight: .bold)
        titleLabel.textColor = .white
        titleLabel.alignment = .center
        titleLabel.frame = NSRect(x: 20, y: 142, width: rect.width - 40, height: 28)
        content.addSubview(titleLabel)
        self.titleLabelField = titleLabel

        statusLabel = NSTextField(labelWithString: tr("Bấm Bắt đầu trên điện thoại", "Tap Start on your phone"))
        statusLabel.font = NSFont.systemFont(ofSize: 12.5, weight: .medium)
        statusLabel.textColor = NSColor(calibratedWhite: 0.62, alpha: 1.0)
        statusLabel.alignment = .center
        statusLabel.lineBreakMode = .byTruncatingTail
        statusLabel.frame = NSRect(x: 16, y: 112, width: rect.width - 32, height: 20)
        content.addSubview(statusLabel)

        let btnFrame = NSRect(x: (rect.width - 208) / 2, y: 38, width: 208, height: 46)
        toggleBgView = NSView(frame: btnFrame)
        toggleBgView.wantsLayer = true
        toggleBgView.layer?.cornerRadius = 23
        toggleBgView.layer?.backgroundColor = activeBlue
        content.addSubview(toggleBgView)

        toggleTitleField = NSTextField(labelWithString: tr("Kết nối", "Connect"))
        toggleTitleField.font = NSFont.systemFont(ofSize: 15.5, weight: .semibold)
        toggleTitleField.textColor = .white
        toggleTitleField.alignment = .center
        toggleTitleField.frame = NSRect(x: 0, y: 12, width: btnFrame.width, height: 22)
        toggleBgView.addSubview(toggleTitleField)

        toggleButton = NSButton(frame: btnFrame)
        toggleButton.title = ""
        toggleButton.isTransparent = true
        toggleButton.isBordered = false
        toggleButton.keyEquivalent = "\r"
        toggleButton.target = self
        toggleButton.action = #selector(toggleDeXClicked)
        content.addSubview(toggleButton)

        SamportLogger.shared.log("APP", "Samport macOS launched (log: \(SamportLogger.shared.logFileURL.path))")
        updateToggleUI()
        window.makeKeyAndOrderFront(nil)
    }

    @objc func selectFoldCoverClicked() {
        switchFoldScreen(inner: false)
    }

    @objc func selectFoldInnerClicked() {
        switchFoldScreen(inner: true)
    }

    @objc func selectResAutoClicked() { applyDeXResolution("auto") }
    @objc func selectRes1080Clicked() { applyDeXResolution("1080p") }
    @objc func selectRes1440Clicked() { applyDeXResolution("1440p") }
    @objc func selectRes4KClicked()   { applyDeXResolution("4k") }

    private func applyDeXResolution(_ pref: String) {
        let changed = (dexResolutionPreference != pref)
        dexResolutionPreference = pref
        updateToggleUI()
        rebuildMenuBarMenu()
        if changed && wfdSession != nil && wfdSession?.wfdMode == 2 {
            statusLabel.stringValue = tr("Đang đổi độ phân giải...", "Switching resolution...")
            startDeXSession()
        }
    }

    private func switchFoldScreen(inner: Bool) {
        selectedFoldInnerScreen = inner
        let targetLogical = inner ? NSSize(width: 2448, height: 1848) : NSSize(width: 1248, height: 1972)
        phoneLogicalSize = targetLogical
        updateToggleUI()

        if let v = dexView, v.isPhoneMirrorMode {
            v.phoneDisplayWidth = targetLogical.width
            v.phoneDisplayHeight = targetLogical.height
            v.needsLayout = true
            v.layoutSubtreeIfNeeded()
        }
        if let win = dexWindow, wfdSession?.wfdMode == 0 {
            let ideal = phoneMirrorWindowSize(for: targetLogical)
            let curFrame = win.frame
            win.setContentSize(ideal)
            let newFrame = win.frame
            let nx = curFrame.midX - (newFrame.width / 2.0)
            let ny = curFrame.midY - (newFrame.height / 2.0)
            win.setFrameOrigin(NSPoint(x: nx, y: ny))
        }

        if wfdSession != nil && wfdSession?.wfdMode == 0 {
            DispatchQueue.global(qos: .userInitiated).async { [weak self] in
                guard let self = self else { return }
                _ = self.sendDaemonCommandSync(inner ? "SET_FOLD_SCREEN:INNER" : "SET_FOLD_SCREEN:OUTER")
                self.pollAndApplyPhoneDisplaySize()
            }
        }
    }

    func updateToggleUI() {
        DispatchQueue.main.async {
            let activeBlue = NSColor(calibratedRed: 37.0/255.0, green: 99.0/255.0, blue: 235.0/255.0, alpha: 1.0).cgColor
            let dangerRed = NSColor(calibratedRed: 218.0/255.0, green: 54.0/255.0, blue: 51.0/255.0, alpha: 1.0).cgColor
            let mutedText = NSColor(calibratedWhite: 0.65, alpha: 1.0)
            let readyCyan = NSColor(calibratedRed: 56.0/255.0, green: 189.0/255.0, blue: 248.0/255.0, alpha: 1.0)

            self.titlebarFoldCoverLabel?.stringValue = self.tr("Màn ngoài", "Cover")
            self.titlebarFoldInnerLabel?.stringValue = self.tr("Màn trong", "Inner")
            self.titlebarFoldPillView?.isHidden = !self.phoneIsFoldable

            if self.selectedFoldInnerScreen {
                self.titlebarFoldInnerBgView?.layer?.backgroundColor = activeBlue
                self.titlebarFoldInnerLabel?.textColor = .white
                self.titlebarFoldCoverBgView?.layer?.backgroundColor = NSColor.clear.cgColor
                self.titlebarFoldCoverLabel?.textColor = mutedText
            } else {
                self.titlebarFoldCoverBgView?.layer?.backgroundColor = activeBlue
                self.titlebarFoldCoverLabel?.textColor = .white
                self.titlebarFoldInnerBgView?.layer?.backgroundColor = NSColor.clear.cgColor
                self.titlebarFoldInnerLabel?.textColor = mutedText
            }

            let nowUptime = ProcessInfo.processInfo.systemUptime
            let slateBg = NSColor(calibratedRed: 51.0/255.0, green: 65.0/255.0, blue: 85.0/255.0, alpha: 1.0).cgColor
            let btnTitle: String
            if self.isWaitingForMirrorAuth {
                self.statusLabel.stringValue = self.tr("Xác thực vân tay / mật khẩu trên điện thoại...", "Authenticate on your phone...")
                self.statusLabel.textColor = readyCyan
                btnTitle = self.tr("Hủy", "Cancel")
                self.toggleBgView.layer?.backgroundColor = dangerRed
            } else if self.isConnecting {
                self.statusLabel.stringValue = self.connectProgressText.isEmpty
                    ? self.tr("Đang kết nối...", "Connecting...")
                    : self.connectProgressText
                self.statusLabel.textColor = readyCyan
                btnTitle = self.tr("Hủy", "Cancel")
                self.toggleBgView.layer?.backgroundColor = slateBg
            } else if let s = self.wfdSession {
                if s.wfdMode == 0 {
                    self.statusLabel.stringValue = s.useWifiLAN
                        ? self.tr("Đang chiếu \(self.phoneDeviceName) (Wi-Fi)", "Mirroring \(self.phoneDeviceName) (Wi-Fi)")
                        : self.tr("Đang chiếu \(self.phoneDeviceName) (USB-C)", "Mirroring \(self.phoneDeviceName) (USB-C)")
                } else {
                    self.statusLabel.stringValue = s.useWifiLAN
                        ? self.tr("Đang phát DeX (Wi-Fi)", "DeX Active (Wi-Fi)")
                        : self.tr("Đang phát DeX (USB-C)", "DeX Active (USB-C)")
                }
                self.statusLabel.textColor = .systemGreen
                btnTitle = self.tr("Ngắt kết nối", "Disconnect")
                self.toggleBgView.layer?.backgroundColor = dangerRed
            } else if !self.lastConnectError.isEmpty && nowUptime < self.lastConnectErrorUntil {
                self.statusLabel.stringValue = self.lastConnectError
                self.statusLabel.textColor = .systemOrange
                btnTitle = self.tr("Kết nối", "Connect")
                self.toggleBgView.layer?.backgroundColor = activeBlue
            } else if self.phoneRemoteReady && self.phoneDaemonAlive {
                let modeName = (self.phonePreferredMode == 0) ? "Mirror" : "DeX"
                self.statusLabel.stringValue = self.tr("Sẵn sàng • \(modeName)", "Ready • \(modeName)")
                self.statusLabel.textColor = readyCyan
                btnTitle = self.tr("Kết nối", "Connect")
                self.toggleBgView.layer?.backgroundColor = activeBlue
            } else if self.phoneApkReachable || self.activeSerial != nil || self.phoneBatteryPercent >= 0 {
                self.statusLabel.stringValue = self.tr("Bấm Bắt đầu trên điện thoại", "Tap Start on your phone")
                self.statusLabel.textColor = mutedText
                btnTitle = self.tr("Kết nối", "Connect")
                self.toggleBgView.layer?.backgroundColor = activeBlue
            } else {
                self.statusLabel.stringValue = self.tr("Chưa tìm thấy điện thoại", "Phone not found")
                self.statusLabel.textColor = mutedText
                btnTitle = self.tr("Kết nối", "Connect")
                self.toggleBgView.layer?.backgroundColor = activeBlue
            }
            self.toggleTitleField.stringValue = btnTitle
            self.toggleButton.setAccessibilityLabel(btnTitle)
            self.toggleButton.setAccessibilityTitle(btnTitle)
            self.updateMenuBarUI()
        }
    }

    func runController(_ args: [String]) -> (code: Int32, out: String) {
        let proc = Process()
        proc.executableURL = URL(fileURLWithPath: "/usr/bin/python3")
        proc.arguments = [controllerScriptPath()] + args
        var env = ProcessInfo.processInfo.environment
        env["PATH"] = "/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin"
        proc.environment = env

        let pipe = Pipe()
        proc.standardOutput = pipe
        proc.standardError = pipe
        do {
            try proc.run()
            proc.waitUntilExit()
            let data = pipe.fileHandleForReading.readDataToEndOfFile()
            let str = String(data: data, encoding: .utf8) ?? ""
            return (proc.terminationStatus, str)
        } catch {
            return (-1, error.localizedDescription)
        }
    }

    func refreshStatus() {
        DispatchQueue.global(qos: .utility).async {
            let now = ProcessInfo.processInfo.systemUptime
            let usbSerial = self.detectPhysicalUSBCableSerial()
            if let serial = usbSerial {
                self.activeSerial = serial
                if self.autoProvisionedSerial != serial {
                    self.autoProvisionedSerial = serial
                    self.provisionPhoneAppAndDaemon(launchOnPhone: true)
                }
                if self.usbForwardedSerial != serial {
                    _ = self.runADB(["forward", "tcp:7240", "tcp:7240"])
                    self.usbForwardedSerial = serial
                }
            } else {
                self.activeSerial = nil
                self.usbForwardedSerial = nil
            }

            // Only broadcast UDP discovery if we don't have a live phone IP or once every 12s
            var udpProbe: (ip: String, hasPerm: Bool, daemonAlive: Bool, ready: Bool, mode: Int)? = nil
            if self.activeWifiIP == nil || (now - self.lastUdpDiscoveryTime) >= 12.0 {
                self.lastUdpDiscoveryTime = now
                udpProbe = self.probePhoneAPKOverUDP()
            }

            DispatchQueue.main.async {
                if let probe = udpProbe {
                    self.phoneApkReachable = true
                    self.phoneDaemonAlive = probe.daemonAlive
                    self.phoneRemoteReady = probe.ready
                    self.phonePreferredMode = probe.mode
                    self.selectedWfdMode = probe.mode
                    if !probe.ip.isEmpty {
                        self.activeWifiIP = probe.ip
                    }
                }
                self.updateToggleUI()
            }
        }
    }

    @objc func toggleDeXClicked() {
        if isWaitingForMirrorAuth {
            cancelPendingMirrorAuth()
        } else if isConnecting {
            connectGeneration += 1
            isConnecting = false
            connectProgressText = ""
            SamportLogger.shared.log("CONNECT", "User cancelled pending connection attempt")
            updateToggleUI()
        } else if wfdSession != nil {
            stopDeXSession()
        } else {
            startDeXSession()
        }
    }

    private func cancelPendingMirrorAuth() {
        let tok = pendingMirrorAuthToken
        authCancelFlag = true
        isWaitingForMirrorAuth = false
        pendingMirrorAuthToken = ""
        SamportLogger.shared.log("AUTH", "User cancelled Mirror authentication on Mac (token=\(tok))")
        if !tok.isEmpty {
            DispatchQueue.global(qos: .userInitiated).async { [weak self] in
                _ = self?.sendDaemonCommandSync("CANCEL_AUTH:\(tok)")
            }
        }
        updateToggleUI()
    }

    private func setConnectError(_ msg: String) {
        DispatchQueue.main.async {
            self.isConnecting = false
            self.connectProgressText = ""
            self.lastConnectError = msg
            self.lastConnectErrorUntil = ProcessInfo.processInfo.systemUptime + 8.0
            self.updateToggleUI()
        }
    }

    private func startDeXSession() {
        if isConnecting { return }
        userInitiatedStop = false
        authCancelFlag = false
        isConnecting = true
        lastConnectError = ""
        lastConnectErrorUntil = 0
        connectGeneration += 1
        let myGen = connectGeneration
        connectProgressText = tr("Đang kiểm tra trạng thái điện thoại...", "Checking phone status...")
        updateToggleUI()
        SamportLogger.shared.log("CONNECT", "User clicked Connect on Mac (gen=\(myGen))")

        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            guard let self = self else { return }
            let isStillValid: () -> Bool = {
                var ok = false
                if Thread.isMainThread {
                    ok = (self.connectGeneration == myGen && self.isConnecting)
                } else {
                    DispatchQueue.main.sync {
                        ok = (self.connectGeneration == myGen && self.isConnecting)
                    }
                }
                return ok
            }

            let usbSerial = self.detectPhysicalUSBCableSerial()
            var useWifi = (usbSerial == nil)
            var targetIP = self.activeWifiIP ?? ""
            var probeDaemonAlive = true

            if let serial = usbSerial {
                self.activeSerial = serial
                if self.autoProvisionedSerial != serial {
                    self.autoProvisionedSerial = serial
                    self.provisionPhoneAppAndDaemon(launchOnPhone: false)
                }
                _ = self.runADB(["forward", "tcp:7240", "tcp:7240"])
                self.usbForwardedSerial = serial
                useWifi = false
                SamportLogger.shared.log("CONNECT", "Selected USB-C transport (serial=\(serial))")
            } else {
                if let probe = self.probePhoneAPKOverUDP() {
                    targetIP = probe.ip
                    probeDaemonAlive = probe.daemonAlive
                    DispatchQueue.main.async {
                        self.activeWifiIP = probe.ip
                        self.phoneApkReachable = true
                        self.phoneDaemonAlive = probe.daemonAlive
                        self.phoneRemoteReady = probe.ready
                        self.phonePreferredMode = probe.mode
                    }
                }
                guard isStillValid() else { return }
                guard !targetIP.isEmpty else {
                    SamportLogger.shared.log("CONNECT", "Failed: phone not found on USB or Wi-Fi")
                    self.setConnectError(self.tr("Không tìm thấy điện thoại", "Phone not found"))
                    return
                }
                SamportLogger.shared.log("CONNECT", "Selected Wi-Fi transport (ip=\(targetIP), daemonAlive=\(probeDaemonAlive))")
            }

            guard isStillValid() else { return }
            let connectHost = useWifi ? targetIP : "127.0.0.1"

            // Step 1: Query phone's passive Ready state & DeX/Mirror toggle from daemon
            var cfgResp: String? = nil
            if !useWifi || probeDaemonAlive {
                for attempt in 0..<3 {
                    guard isStillValid() else { return }
                    if let r = self.sendDaemonCommandToHost(host: connectHost, cmd: "GET_REMOTE_CONFIG"),
                       r.hasPrefix("REMOTE_CONFIG:") {
                        cfgResp = r
                        break
                    }
                    if attempt < 2 { Thread.sleep(forTimeInterval: 0.25) }
                }
            }

            // Step 1b: If daemon is unreachable (e.g. post-reboot or daemon exited), automatically recover it!
            if cfgResp == nil {
                guard isStillValid() else { return }
                DispatchQueue.main.async {
                    guard self.connectGeneration == myGen && self.isConnecting else { return }
                    self.connectProgressText = self.tr("Đang khởi động lại dịch vụ điện thoại...", "Recovering phone service...")
                    self.updateToggleUI()
                }
                let recovered = self.recoverPhoneDaemonIfNeeded(useWifi: useWifi, usbSerial: usbSerial, wifiIP: targetIP)
                if recovered {
                    for attempt in 0..<5 {
                        guard isStillValid() else { return }
                        if let r = self.sendDaemonCommandToHost(host: connectHost, cmd: "GET_REMOTE_CONFIG"),
                           r.hasPrefix("REMOTE_CONFIG:") {
                            cfgResp = r
                            break
                        }
                        if attempt < 4 { Thread.sleep(forTimeInterval: 0.25) }
                    }
                }
            }

            guard isStillValid() else { return }
            guard let validCfgResp = cfgResp else {
                SamportLogger.shared.log("CONNECT", "Daemon unreachable at \(connectHost):7240 even after recovery attempt")
                DispatchQueue.main.async { self.phoneDaemonAlive = false }
                let msg = useWifi
                    ? self.tr("Dịch vụ điện thoại chưa chạy — cắm cáp USB 1 lần để khởi chạy", "Phone service offline — plug in USB once to start")
                    : self.tr("Không kết nối được dịch vụ điện thoại", "Cannot reach phone service")
                self.setConnectError(msg)
                return
            }

            let cfgParts = validCfgResp.dropFirst("REMOTE_CONFIG:".count).components(separatedBy: ":")
            let ready = (cfgParts.count >= 1) && (cfgParts[0].trimmingCharacters(in: .whitespacesAndNewlines) == "1")
            let mode = (cfgParts.count >= 2 && cfgParts[1].trimmingCharacters(in: .whitespacesAndNewlines) == "0") ? 0 : 2

            DispatchQueue.main.async {
                self.phoneDaemonAlive = true
                self.phoneRemoteReady = ready
                self.phonePreferredMode = mode
                self.selectedWfdMode = mode
            }

            guard ready else {
                SamportLogger.shared.log("CONNECT", "Blocked: phone is NOT Ready (user must tap Start on phone)")
                self.setConnectError(self.tr("Mở Samport trên điện thoại và bấm Bắt đầu", "Open Samport on phone and tap Start"))
                DispatchQueue.main.async {
                    self.showFloatingToastBanner(
                        title: self.tr("Điện thoại chưa sẵn sàng", "Phone Not Ready"),
                        subtitle: self.tr("Mở Samport trên điện thoại, chọn DeX/Mirror rồi bấm Bắt đầu", "Open Samport on your phone, select DeX/Mirror, then tap Start"),
                        body: "",
                        isOTP: false
                    )
                }
                return
            }

            // Step 2: Launch DeX or Mirror directly.
            // In Mirror mode, Android OS itself handles Lockscreen (fingerprint / passcode) natively;
            // once Android OS unlocks, Fold8DeXDaemon automatically shows the remote status curtain!
            let modeLabel = (mode == 0) ? "Mirror" : "DeX"
            SamportLogger.shared.log("CONNECT", "Phone Ready in \(modeLabel) mode -> launching \(modeLabel) window (gen=\(myGen))")
            DispatchQueue.main.async {
                guard self.connectGeneration == myGen && self.isConnecting else { return }
                self.isConnecting = false
                self.connectProgressText = ""
                self.openDeXDisplayWindow(useWifiLAN: useWifi, phoneIP: connectHost, fps: 60, alreadyTriggeredOnPhone: false, authToken: "")
                self.updateToggleUI()
            }
        }
    }

    private func sendDaemonCommandToHost(host: String, cmd: String) -> String? {
        let fd = connectDaemonSocket(host: host, timeoutSec: 3)
        guard fd >= 0 else { return nil }
        defer { close(fd) }
        var tv = timeval(tv_sec: 5, tv_usec: 0)
        setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, socklen_t(MemoryLayout<timeval>.size))
        guard sendAll(fd: fd, bytes: Array("CMD\n\(cmd)\n".utf8)) else { return nil }
        var buf = [UInt8](repeating: 0, count: 4096)
        let n = recv(fd, &buf, buf.count, 0)
        guard n > 0 else { return nil }
        return String(bytes: buf[0..<n], encoding: .utf8)?.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    private func stopDeXSession() {
        SamportLogger.shared.log("SESSION", "User clicked Disconnect on Mac")
        userInitiatedStop = true
        authCancelFlag = true
        isConnecting = false
        connectGeneration += 1
        connectProgressText = ""
        isWaitingForMirrorAuth = false
        pendingMirrorAuthToken = ""
        let s = wfdSession
        wfdSession = nil
        s?.stop()
        closeDeXWindowSafely()
        if let ip = activeWifiIP, !ip.isEmpty {
            sendUDPToPhoneAPK(phoneIP: ip, message: "MAC_REQUEST_STOP")
        }
        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            _ = self?.sendDaemonCommandSync("STOP_WFD_DEX")
        }
        updateToggleUI()
        showControlWindowAfterRemoteEnded()
        DispatchQueue.global(qos: .userInitiated).async {
            if let serial = self.activeSerial, !serial.isEmpty {
                _ = self.runController(["cleanup", "--json"])
            }
            self.refreshStatus()
        }
    }

    private func closeDeXWindowSafely() {
        guard let win = dexWindow else { return }
        dexWindow = nil
        dexView = nil
        titlebarFoldPillView = nil
        titlebarFoldCoverBgView = nil
        titlebarFoldInnerBgView = nil
        titlebarFoldCoverLabel = nil
        titlebarFoldInnerLabel = nil
        win.delegate = nil
        win.orderOut(nil)
    }

    private func attachFoldScreenPill(to headerView: NSView) {
        let pillW: CGFloat = 158
        let pillH: CGFloat = 22
        let pill = NSView(frame: NSRect(x: max(84, headerView.bounds.width - pillW - 10), y: (headerView.bounds.height - pillH) / 2.0, width: pillW, height: pillH))
        pill.autoresizingMask = [.minXMargin]
        pill.wantsLayer = true
        pill.layer?.cornerRadius = 11
        pill.layer?.backgroundColor = NSColor(calibratedRed: 17.0/255.0, green: 24.0/255.0, blue: 60.0/255.0, alpha: 0.92).cgColor
        pill.isHidden = !phoneIsFoldable
        headerView.addSubview(pill)
        self.titlebarFoldPillView = pill

        let coverFrame = NSRect(x: 2, y: 2, width: 76, height: 18)
        let coverBg = NSView(frame: coverFrame)
        coverBg.wantsLayer = true
        coverBg.layer?.cornerRadius = 9
        pill.addSubview(coverBg)

        let coverLbl = NSTextField(labelWithString: tr("Màn ngoài", "Cover"))
        coverLbl.font = NSFont.boldSystemFont(ofSize: 11)
        coverLbl.alignment = .center
        coverLbl.frame = NSRect(x: 0, y: 2, width: coverFrame.width, height: 14)
        coverBg.addSubview(coverLbl)

        let btnCover = NSButton(frame: coverFrame)
        btnCover.title = ""
        btnCover.isTransparent = true
        btnCover.isBordered = false
        btnCover.target = self
        btnCover.action = #selector(selectFoldCoverClicked)
        pill.addSubview(btnCover)

        let innerFrame = NSRect(x: 80, y: 2, width: 76, height: 18)
        let innerBg = NSView(frame: innerFrame)
        innerBg.wantsLayer = true
        innerBg.layer?.cornerRadius = 9
        pill.addSubview(innerBg)

        let innerLbl = NSTextField(labelWithString: tr("Màn trong", "Inner"))
        innerLbl.font = NSFont.boldSystemFont(ofSize: 11)
        innerLbl.alignment = .center
        innerLbl.frame = NSRect(x: 0, y: 2, width: innerFrame.width, height: 14)
        innerBg.addSubview(innerLbl)

        let btnInner = NSButton(frame: innerFrame)
        btnInner.title = ""
        btnInner.isTransparent = true
        btnInner.isBordered = false
        btnInner.target = self
        btnInner.action = #selector(selectFoldInnerClicked)
        pill.addSubview(btnInner)

        self.titlebarFoldCoverBgView = coverBg
        self.titlebarFoldInnerBgView = innerBg
        self.titlebarFoldCoverLabel = coverLbl
        self.titlebarFoldInnerLabel = innerLbl
    }

    private func openDeXDisplayWindow(useWifiLAN: Bool, phoneIP: String, fps: Int, alreadyTriggeredOnPhone: Bool = false, authToken: String = "") {
        let prevMode = wfdSession?.wfdMode
        if let prevSession = wfdSession {
            wfdSession = nil
            prevSession.suppressDisconnectCleanup = true
            prevSession.stop()
        }
        let sameModeAsPrev = (prevMode != nil && prevMode == selectedWfdMode)
        let previousFrame = sameModeAsPrev ? dexWindow?.frame : nil
        closeDeXWindowSafely()

        let isPhoneMode = (selectedWfdMode == 0)
        if isPhoneMode {
            phoneLogicalSize = selectedFoldInnerScreen
                ? NSSize(width: 2448, height: 1848)
                : NSSize(width: 1248, height: 1972)
        }
        let defaultSize = isPhoneMode
            ? phoneMirrorWindowSize(for: phoneLogicalSize)
            : NSSize(width: 1360, height: 765)
        let winRect = previousFrame ?? NSRect(x: 0, y: 0, width: defaultSize.width, height: defaultSize.height)
        let style: NSWindow.StyleMask = isPhoneMode
            ? [.titled, .closable, .miniaturizable, .resizable, .fullSizeContentView]
            : [.titled, .closable, .miniaturizable, .resizable]
        let dWin = NSWindow(
            contentRect: NSRect(x: 0, y: 0, width: winRect.width, height: winRect.height),
            styleMask: style,
            backing: .buffered,
            defer: false
        )
        dWin.isReleasedWhenClosed = false
        dWin.title = isPhoneMode ? tr("Samport — Điện thoại", "Samport — Phone Mirror") : "Samport — Samsung DeX"
        dWin.minSize = isPhoneMode ? NSSize(width: 280, height: 360) : NSSize(width: 800, height: 450)
        if isPhoneMode {
            dWin.titlebarAppearsTransparent = true
            dWin.titleVisibility = .hidden
            dWin.isMovableByWindowBackground = false
            dWin.isOpaque = false
            dWin.backgroundColor = .clear
            dWin.hasShadow = true
            dWin.acceptsMouseMovedEvents = true
        } else {
            dWin.backgroundColor = .black
            dWin.acceptsMouseMovedEvents = true
        }
        dWin.collectionBehavior = [.fullScreenPrimary, .managed]
        dWin.delegate = self
        if let prev = previousFrame {
            dWin.setFrame(prev, display: true)
        } else {
            dWin.center()
        }

        let vView = DeXInteractiveView(frame: NSRect(x: 0, y: 0, width: winRect.width, height: winRect.height))
        vView.isPhoneMirrorMode = isPhoneMode
        vView.isWifiLAN = useWifiLAN
        vView.phoneDisplayWidth = phoneLogicalSize.width
        vView.phoneDisplayHeight = phoneLogicalSize.height
        vView.autoresizingMask = [.width, .height]
        vView.onSpecialKeyEvent = { [weak self] keyCode in
            self?.sendDeXKeyEvent(keyCode)
        }
        vView.onRightClick = { [weak self] x, y in
            self?.sendDeXRightClick(x: x, y: y)
        }
        vView.onCommitTextSync = { [weak self] delCount, text in
            self?.commitTextSync(deleteCount: delCount, text: text)
        }
        vView.onCommandShortcut = { [weak self] action in
            self?.handleCommandShortcut(action)
        }
        vView.onFilesDropped = { [weak self] urls in
            self?.handleFilesDropped(urls)
        }

        if isPhoneMode {
            // iPhone-Mirroring-style rounded phone bezel with floating pop-up titlebar ABOVE the bezel (0% overlap with Android status bar)
            let hoverRoot = PhoneMirrorHoverRootView(frame: NSRect(x: 0, y: 0, width: winRect.width, height: winRect.height))
            hoverRoot.autoresizingMask = [.width, .height]
            hoverRoot.attachPhoneView(vView)
            attachFoldScreenPill(to: hoverRoot.hoverHeaderView)
            dWin.contentView = hoverRoot
            dWin.invalidateShadow()
            hoverRoot.setTrafficLightsVisible(false, animated: false)
        } else {
            guard let content = dWin.contentView else { return }
            vView.frame = content.bounds
            content.addSubview(vView)
        }

        self.dexWindow = dWin
        self.dexView = vView
        // Hide the main Samport control window while the remote DeX / Phone Mirror window is active
        self.window?.orderOut(nil)
        dWin.makeKeyAndOrderFront(nil)
        dWin.makeFirstResponder(vView)

        let resSpec = dexResolutionSpec()
        let effW = isPhoneMode ? 1920 : resSpec.width
        let effH = isPhoneMode ? 1080 : resSpec.height
        let effFps = isPhoneMode ? fps : resSpec.fps
        var sessionRef: WFDSinkSession?
        let session = WFDSinkSession(
            useWifiLAN: useWifiLAN,
            phoneIP: phoneIP,
            notifyPhoneIP: activeWifiIP ?? phoneIP,
            targetWidth: effW,
            targetHeight: effH,
            fps: effFps,
            wfdMode: selectedWfdMode,
            foldInnerScreen: selectedFoldInnerScreen,
            alreadyTriggeredOnPhone: alreadyTriggeredOnPhone,
            authToken: authToken,
            displayLayer: vView.displayLayer,
            runADBCommand: { [weak self] args in
                self?.runADB(args) ?? ""
            },
            sendDaemonCommand: { [weak self] cmd in
                self?.sendDaemonCommandSync(cmd)
            },
            sendPhoneUDP: { [weak self] ip, msg in
                self?.sendUDPToPhoneAPK(phoneIP: ip, message: msg)
            },
            onLog: { msg in
                SamportLogger.shared.log("WFD", msg)
            },
            onStatusUpdate: { [weak self] status in
                guard let self = self, !isPhoneMode else { return }
                DispatchQueue.main.async {
                    self.dexWindow?.title = "Samport — \(status)"
                }
            },
            onSessionEnded: { [weak self] in
                guard let self = self else { return }
                guard let endedSession = sessionRef, self.wfdSession === endedSession else { return }
                let wasWiredUSB = !endedSession.useWifiLAN
                let wasUserStop = self.userInitiatedStop
                self.wfdSession = nil
                self.closeDeXWindowSafely()
                self.updateToggleUI()

                if wasWiredUSB && !wasUserStop && !self.isSwitchingTransport {
                    DispatchQueue.global(qos: .userInitiated).async {
                        if self.detectPhysicalUSBCableSerial() == nil {
                            // USB-C cable was unplugged mid-session -> hand over cleanly to Wi-Fi for both DeX & Mirror
                            let probe = self.probePhoneAPKOverUDP()
                            let wifiIP = probe?.ip ?? (self.activeWifiIP ?? "")
                            var readyOnPhone = false
                            if !wifiIP.isEmpty,
                               let cfg = self.sendDaemonCommandToHost(host: wifiIP, cmd: "GET_REMOTE_CONFIG"),
                               cfg.hasPrefix("REMOTE_CONFIG:") {
                                let p = cfg.dropFirst("REMOTE_CONFIG:".count).components(separatedBy: ":")
                                readyOnPhone = (p.count >= 1 && p[0].trimmingCharacters(in: .whitespacesAndNewlines) == "1")
                            }
                            DispatchQueue.main.async {
                                if !wifiIP.isEmpty {
                                    self.activeWifiIP = wifiIP
                                }
                                if !wifiIP.isEmpty && readyOnPhone && self.wfdSession == nil && !self.userInitiatedStop {
                                    let modeName = (endedSession.wfdMode == 0) ? "Mirror" : "DeX"
                                    SamportLogger.shared.log("TRANSPORT", "USB-C unplugged mid-\(modeName) -> handing over to Wi-Fi (\(wifiIP))")
                                    self.selectedWfdMode = endedSession.wfdMode
                                    self.statusLabel.stringValue = self.tr("Đang chuyển sang Không dây...", "Switching to Wireless...")
                                    self.openDeXDisplayWindow(useWifiLAN: true, phoneIP: wifiIP, fps: 60, alreadyTriggeredOnPhone: false)
                                    self.updateToggleUI()
                                } else {
                                    self.showControlWindowAfterRemoteEnded()
                                    self.refreshStatus()
                                }
                            }
                            return
                        }
                        self.showControlWindowAfterRemoteEnded()
                        self.refreshStatus()
                    }
                } else {
                    SamportLogger.shared.log("SESSION", "Remote session ended (mode=\(endedSession.wfdMode == 0 ? "Mirror" : "DeX"))")
                    self.showControlWindowAfterRemoteEnded()
                    self.refreshStatus()
                }
            }
        )
        sessionRef = session
        session.demuxer.audioPlayer.isMuted = false
        session.demuxer.onVideoDimensionsChanged = { [weak self, weak session] w, h in
            session?.uibc.streamWidth = w
            session?.uibc.streamHeight = h
            if let v = self?.dexView {
                v.streamWidth = CGFloat(w)
                v.streamHeight = CGFloat(h)
                v.needsLayout = true
                v.layoutSubtreeIfNeeded()
            }
        }
        vView.uibc = session.uibc
        vView.daemonInput = session.daemonInput
        self.wfdSession = session
        session.start()
        updateToggleUI()

        if isPhoneMode {
            DispatchQueue.global(qos: .userInitiated).asyncAfter(deadline: .now() + 0.85) { [weak self] in
                self?.pollAndApplyPhoneDisplaySize()
            }
        }
    }

    private func daemonTargetHosts() -> [String] {
        var hosts = [String]()
        let isWired = (wfdSession?.useWifiLAN == false)
        if isWired {
            hosts.append("127.0.0.1")
        }
        if let ip = activeWifiIP, !ip.isEmpty, ip != "127.0.0.1" {
            hosts.append(ip)
        }
        if !isWired {
            hosts.append("127.0.0.1")
        }
        return hosts
    }

    private func sendDaemonCommandSync(_ cmd: String) -> String? {
        let isLongCmd = cmd.hasPrefix("START_WFD_DEX:") || cmd == "STOP_WFD_DEX" || cmd.hasPrefix("SET_FOLD_SCREEN:")
        let recvTimeoutSec: Int = isLongCmd ? 6 : 2
        for host in daemonTargetHosts() {
            let fd = connectDaemonSocket(host: host, timeoutSec: 2)
            if fd >= 0 {
                defer { close(fd) }
                var tv = timeval(tv_sec: recvTimeoutSec, tv_usec: 0)
                setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, socklen_t(MemoryLayout<timeval>.size))
                let payload = Array(("CMD\n" + cmd + "\n").utf8)
                if sendAll(fd: fd, bytes: payload) {
                    var respData = Data()
                    var buf = [UInt8](repeating: 0, count: 4096)
                    while true {
                        let n = recv(fd, &buf, buf.count, 0)
                        if n > 0 {
                            respData.append(buf, count: n)
                            if respData.contains(0x0A) { break }
                        } else {
                            break
                        }
                    }
                    if let s = String(data: respData, encoding: .utf8)?.trimmingCharacters(in: .whitespacesAndNewlines), !s.isEmpty {
                        return s
                    }
                }
            }
        }

        // UDP fallback via the phone app (:7238), which relays to the daemon. Messages are sealed
        // with the pairing key; the daemon's own UDP :7239 only accepts commands from the phone itself.
        if let ip = activeWifiIP, !ip.isEmpty, ip != "127.0.0.1" {
            for port: UInt16 in [7238] {
                let fd = socket(AF_INET, SOCK_DGRAM, 0)
                if fd >= 0 {
                    defer { close(fd) }
                    var tv = timeval(tv_sec: 0, tv_usec: 600_000)
                    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, socklen_t(MemoryLayout<timeval>.size))
                    var addr = sockaddr_in()
                    addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
                    addr.sin_family = sa_family_t(AF_INET)
                    addr.sin_port = port.bigEndian
                    if inet_pton(AF_INET, ip, &addr.sin_addr) == 1 {
                        guard let bytes = sealUDPMessage(cmd) else { return nil }
                        bytes.withUnsafeBytes { raw in
                            guard let base = raw.baseAddress else { return }
                            withUnsafePointer(to: &addr) {
                                $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { sa in
                                    _ = sendto(fd, base, bytes.count, 0, sa, socklen_t(MemoryLayout<sockaddr_in>.size))
                                }
                            }
                        }
                        var buf = [UInt8](repeating: 0, count: 8192)
                        let n = recv(fd, &buf, buf.count, 0)
                        if n > 0, let s = openUDPReply(Array(buf[0..<n])) {
                            return s
                        }
                    }
                }
            }
        }
        return nil
    }

    private func commitTextSync(deleteCount: Int, text: String) {
        let b64 = text.data(using: .utf8)?.base64EncodedString() ?? ""
        _ = sendDaemonCommandSync("COMMIT_TEXT:\(deleteCount):\(b64)")
    }

    private func handleCommandShortcut(_ action: String) {
        switch action {
        case "CAPTURE_SCREENSHOT":
            capturePhoneScreenshotToClipboard()
        case "PULL_LATEST_IMAGE":
            pullLatestPhoneImageToClipboard()
        case "HANDOFF_URL_TO_PHONE":
            handoffMacUrlToPhone()
        case "SELECT_ALL":
            DispatchQueue.global(qos: .userInteractive).async { [weak self] in
                _ = self?.sendDaemonCommandSync("SELECT_ALL")
            }
        case "UNDO":
            DispatchQueue.global(qos: .userInteractive).async { [weak self] in
                _ = self?.sendDaemonCommandSync("UNDO")
            }
        case "REDO":
            DispatchQueue.global(qos: .userInteractive).async { [weak self] in
                _ = self?.sendDaemonCommandSync("REDO")
            }
        case "PASTE":
            let pb = NSPasteboard.general
            let str = pb.string(forType: .string) ?? ""
            if str.isEmpty, let pngData = extractPasteboardImagePNGData() {
                pasteImageToPhone(pngData: pngData)
                return
            }
            guard !str.isEmpty else { return }
            lastSyncedPhoneClipboard = str
            let b64 = str.data(using: .utf8)?.base64EncodedString() ?? ""
            DispatchQueue.global(qos: .userInteractive).async { [weak self] in
                _ = self?.sendDaemonCommandSync("PASTE_CLIP:\(b64)")
            }
        case "COPY", "CUT":
            let cmd = (action == "CUT") ? "CUT_CLIP" : "COPY_CLIP"
            DispatchQueue.global(qos: .userInteractive).async { [weak self] in
                guard let self = self, let resp = self.sendDaemonCommandSync(cmd),
                      resp.hasPrefix("CLIP_DATA:") else { return }
                let b64 = String(resp.dropFirst("CLIP_DATA:".count))
                guard !b64.isEmpty, let data = Data(base64Encoded: b64),
                      let text = String(data: data, encoding: .utf8), !text.isEmpty else { return }
                DispatchQueue.main.async {
                    self.lastSyncedPhoneClipboard = text
                    let pb = NSPasteboard.general
                    pb.clearContents()
                    pb.setString(text, forType: .string)
                }
            }
        default:
            break
        }
    }

    private func handleFilesDropped(_ urls: [URL]) {
        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            guard let self = self else { return }
            for fileURL in urls {
                let fileName = fileURL.lastPathComponent
                guard !fileName.isEmpty else { continue }
                DispatchQueue.main.async {
                    self.statusLabel.stringValue = self.tr("Đang gửi: \(fileName)...", "Sending: \(fileName)...")
                }
                let ok = self.streamFileToPhoneDownload(fileURL: fileURL)
                DispatchQueue.main.async {
                    if ok {
                        self.statusLabel.stringValue = self.tr("Đã lưu Download: \(fileName)", "Saved to Download: \(fileName)")
                    } else {
                        self.statusLabel.stringValue = self.tr("Lỗi gửi file: \(fileName)", "Failed to send: \(fileName)")
                    }
                }
            }
            DispatchQueue.main.asyncAfter(deadline: .now() + 2.5) { [weak self] in
                self?.updateToggleUI()
            }
        }
    }

    private func streamFileToPhoneDownload(fileURL: URL) -> Bool {
        var isDir: ObjCBool = false
        guard FileManager.default.fileExists(atPath: fileURL.path, isDirectory: &isDir) else { return false }

        // If a directory is dropped and USB-C is connected, adb push handles recursive directories automatically
        if isDir.boolValue {
            if let serial = detectPhysicalUSBCableSerial() {
                activeSerial = serial
                let dest = "/sdcard/Download/\(fileURL.lastPathComponent)"
                let out = runADB(["push", fileURL.path, dest])
                return !out.lowercased().contains("error:")
            }
            return false
        }

        guard let attr = try? FileManager.default.attributesOfItem(atPath: fileURL.path),
              let fileSizeNum = attr[.size] as? NSNumber else { return false }
        let fileSize = fileSizeNum.int64Value
        let nameBytes = Array(fileURL.lastPathComponent.utf8)

        for host in daemonTargetHosts() {
            let fd = connectDaemonSocket(host: host, timeoutSec: 3)
            if fd >= 0 {
                defer { close(fd) }
                var hdr = [UInt8]()
                hdr.append(contentsOf: Array("FILE".utf8))
                var nameLenBE = UInt32(nameBytes.count).bigEndian
                withUnsafeBytes(of: &nameLenBE) { hdr.append(contentsOf: $0) }
                hdr.append(contentsOf: nameBytes)
                var sizeBE = UInt64(bitPattern: fileSize).bigEndian
                withUnsafeBytes(of: &sizeBE) { hdr.append(contentsOf: $0) }

                guard sendAll(fd: fd, bytes: hdr) else { continue }
                guard let fh = try? FileHandle(forReadingFrom: fileURL) else { continue }
                defer { try? fh.close() }

                var sentAll = true
                while true {
                    let chunk = fh.readData(ofLength: 65536)
                    if chunk.isEmpty { break }
                    if !sendAll(fd: fd, bytes: Array(chunk)) {
                        sentAll = false
                        break
                    }
                }
                if !sentAll { continue }

                var tv = timeval(tv_sec: 5, tv_usec: 0)
                setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, socklen_t(MemoryLayout<timeval>.size))
                var respBuf = [UInt8](repeating: 0, count: 1024)
                let n = recv(fd, &respBuf, respBuf.count, 0)
                if n > 0, let s = String(bytes: respBuf[0..<n], encoding: .utf8), s.hasPrefix("OK:") {
                    return true
                }
            }
        }

        // Fallback via USB ADB push if connected via cable
        if let serial = detectPhysicalUSBCableSerial() {
            activeSerial = serial
            let dest = "/sdcard/Download/\(fileURL.lastPathComponent)"
            let out = runADB(["push", fileURL.path, dest])
            _ = runADB(["shell", "am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d \"file://\(dest)\""])
            return !out.lowercased().contains("error:")
        }
        return false
    }

    private func sendDeXRightClick(x: Int, y: Int) {
        DispatchQueue.global(qos: .userInteractive).async { [weak self] in
            guard let self = self else { return }
            if let resp = self.sendDaemonCommandSync("RIGHT_CLICK:\(x):\(y)"), resp.hasPrefix("OK:") {
                return
            }
            self.sendDeXKeyEvent(4)
        }
    }

    private func sendDeXKeyEvent(_ keyCode: Int) {
        DispatchQueue.global(qos: .userInteractive).async { [weak self] in
            guard let self = self else { return }
            if let resp = self.sendDaemonCommandSync("KEYEVENT:\(keyCode)"), resp.hasPrefix("OK:") {
                return
            }
            let out = self.runADB(["shell", "cmd", "display", "get-displays", "-i"])
            let nums = out.components(separatedBy: CharacterSet.decimalDigits.inverted)
                .compactMap { Int($0) }
                .filter { $0 > 0 }
            let dexId = nums.max() ?? 0
            if dexId > 0 {
                _ = self.runADB(["shell", "input", "-d", "\(dexId)", "keyevent", "\(keyCode)"])
            } else {
                _ = self.runADB(["shell", "input", "keyevent", "\(keyCode)"])
            }
        }
    }

    func windowDidResignKey(_ notification: Notification) {
        if let win = notification.object as? NSWindow, win == dexWindow, wfdSession != nil {
            // Auto-sync phone clipboard to Mac when user switches from DeX window to any macOS app
            DispatchQueue.global(qos: .utility).async { [weak self] in
                guard let self = self, let resp = self.sendDaemonCommandSync("GET_CLIP"),
                      resp.hasPrefix("CLIP_DATA:") else { return }
                let b64 = String(resp.dropFirst("CLIP_DATA:".count))
                guard !b64.isEmpty, let data = Data(base64Encoded: b64),
                      let text = String(data: data, encoding: .utf8),
                      !text.isEmpty, text != self.lastSyncedPhoneClipboard else { return }
                DispatchQueue.main.async {
                    self.lastSyncedPhoneClipboard = text
                    let pb = NSPasteboard.general
                    pb.clearContents()
                    pb.setString(text, forType: .string)
                }
            }
        }
    }

    func windowWillClose(_ notification: Notification) {
        if let closedWin = notification.object as? NSWindow, closedWin == dexWindow {
            userInitiatedStop = true
            dexWindow = nil
            dexView = nil
            let s = wfdSession
            wfdSession = nil
            s?.stop()
            if let ip = activeWifiIP, !ip.isEmpty {
                sendUDPToPhoneAPK(phoneIP: ip, message: "MAC_REQUEST_STOP")
            }
            updateToggleUI()
            showControlWindowAfterRemoteEnded()
        }
    }

    // MARK: - Samport Continuity Suite (Menu Bar Extra, Auto-OTP, Screenshot/Image Clipboard, Calls, Media & Web Handoff)

    private func sfSymbol(_ name: String) -> NSImage? {
        let img = NSImage(systemSymbolName: name, accessibilityDescription: nil)
        img?.isTemplate = true
        return img
    }

    func buildMenuBarStatusItem() {
        let item = NSStatusBar.system.statusItem(withLength: NSStatusItem.variableLength)
        item.button?.image = sfSymbol("iphone")
        item.button?.imagePosition = .imageLeading
        item.button?.title = " Samport"
        item.button?.font = NSFont.systemFont(ofSize: 12.5, weight: .semibold)
        self.statusItem = item
        rebuildMenuBarMenu()
    }

    func menuWillOpen(_ menu: NSMenu) {
        // Refresh battery/DND/media immediately when user clicks the Menu Bar icon
        lastContinuityPollTime = ProcessInfo.processInfo.systemUptime
        pollContinuityState()
    }

    func rebuildMenuBarMenu() {
        guard let item = statusItem else { return }
        let dev = phoneDeviceName
        let resSpec = dexResolutionSpec()
        let curRes = dexResolutionPreference
        let menu = NSMenu(title: "Samport")
        menu.delegate = self

        let header = NSMenuItem(title: tr("\(dev) • Chưa kết nối", "\(dev) • Disconnected"), action: nil, keyEquivalent: "")
        header.isEnabled = false
        menu.addItem(header)
        self.menuHeaderItem = header

        let showWinItem = NSMenuItem(title: tr("Mở Samport", "Open Samport"), action: #selector(menuShowControlPanelClicked), keyEquivalent: "")
        showWinItem.image = sfSymbol("macwindow")
        showWinItem.target = self
        menu.addItem(showWinItem)

        menu.addItem(NSMenuItem.separator())

        let connectItem = NSMenuItem(title: tr("Kết nối", "Connect"), action: #selector(menuToggleConnectClicked), keyEquivalent: "")
        connectItem.image = sfSymbol("bolt.horizontal.circle")
        connectItem.target = self
        menu.addItem(connectItem)
        self.menuConnectItem = connectItem

        menu.addItem(NSMenuItem.separator())

        // Minimalist Continuity Submenu (keeps top-level Menu Bar calm & compact while preserving all shortcuts & tools)
        let toolsParent = NSMenuItem(title: tr("Tiện ích", "Continuity"), action: nil, keyEquivalent: "")
        toolsParent.image = sfSymbol("square.grid.2x2")
        let toolsSub = NSMenu(title: "Continuity")

        let screenshotItem = NSMenuItem(title: tr("Chụp màn hình vào Clipboard", "Capture Screenshot to Clipboard"), action: #selector(menuCaptureScreenshotClicked), keyEquivalent: "S")
        screenshotItem.keyEquivalentModifierMask = [.command, .shift]
        screenshotItem.image = sfSymbol("camera")
        screenshotItem.target = self
        toolsSub.addItem(screenshotItem)

        let pullImgItem = NSMenuItem(title: tr("Lấy ảnh mới nhất vào Clipboard", "Pull Latest Photo to Clipboard"), action: #selector(menuPullLatestImageClicked), keyEquivalent: "C")
        pullImgItem.keyEquivalentModifierMask = [.command, .shift]
        pullImgItem.image = sfSymbol("photo")
        pullImgItem.target = self
        toolsSub.addItem(pullImgItem)

        let pasteImgItem = NSMenuItem(title: tr("Gửi ảnh Clipboard sang điện thoại", "Send Clipboard Image to Phone"), action: #selector(menuSendClipboardImageClicked), keyEquivalent: "")
        pasteImgItem.image = sfSymbol("square.and.arrow.up")
        pasteImgItem.target = self
        toolsSub.addItem(pasteImgItem)

        toolsSub.addItem(NSMenuItem.separator())

        let handoffToPhoneItem = NSMenuItem(title: tr("Mở Tab trình duyệt trên điện thoại", "Open Browser Tab on Phone"), action: #selector(menuHandoffUrlToPhoneClicked), keyEquivalent: "U")
        handoffToPhoneItem.keyEquivalentModifierMask = [.command, .shift]
        handoffToPhoneItem.image = sfSymbol("safari")
        handoffToPhoneItem.target = self
        toolsSub.addItem(handoffToPhoneItem)

        let pullUrlItem = NSMenuItem(title: tr("Mở trang web từ điện thoại lên Mac", "Open Phone Web Page on Mac"), action: #selector(menuPullBrowserUrlFromPhoneClicked), keyEquivalent: "")
        pullUrlItem.image = sfSymbol("arrow.up.forward.app")
        pullUrlItem.target = self
        toolsSub.addItem(pullUrlItem)

        toolsSub.addItem(NSMenuItem.separator())

        let nowPlaying = NSMenuItem(title: tr("Điều khiển Nhạc", "Media Controls"), action: nil, keyEquivalent: "")
        nowPlaying.image = sfSymbol("music.note")
        nowPlaying.isEnabled = false
        toolsSub.addItem(nowPlaying)
        self.menuNowPlayingItem = nowPlaying

        let playPauseItem = NSMenuItem(title: tr("Phát / Tạm dừng", "Play / Pause"), action: #selector(menuMediaPlayPauseClicked), keyEquivalent: "")
        playPauseItem.image = sfSymbol("playpause.fill")
        playPauseItem.target = self
        toolsSub.addItem(playPauseItem)

        let nextTrackItem = NSMenuItem(title: tr("Bài tiếp theo", "Next Track"), action: #selector(menuMediaNextClicked), keyEquivalent: "")
        nextTrackItem.image = sfSymbol("forward.end.fill")
        nextTrackItem.target = self
        toolsSub.addItem(nextTrackItem)

        let prevTrackItem = NSMenuItem(title: tr("Bài trước đó", "Previous Track"), action: #selector(menuMediaPrevClicked), keyEquivalent: "")
        prevTrackItem.image = sfSymbol("backward.end.fill")
        prevTrackItem.target = self
        toolsSub.addItem(prevTrackItem)

        toolsSub.addItem(NSMenuItem.separator())

        let dndItem = NSMenuItem(title: tr("Không làm phiền (DND)", "Do Not Disturb"), action: #selector(menuToggleDndClicked), keyEquivalent: "")
        dndItem.image = sfSymbol("moon.fill")
        dndItem.target = self
        toolsSub.addItem(dndItem)
        self.menuDndItem = dndItem

        let hotspotItem = NSMenuItem(title: tr("Điểm phát sóng 5G", "5G Hotspot"), action: #selector(menuToggleHotspotClicked), keyEquivalent: "")
        hotspotItem.image = sfSymbol("personalhotspot")
        hotspotItem.target = self
        toolsSub.addItem(hotspotItem)
        self.menuHotspotItem = hotspotItem

        let ringItem = NSMenuItem(title: tr("Đổ chuông tìm điện thoại", "Ring Phone"), action: #selector(menuRingPhoneClicked), keyEquivalent: "")
        ringItem.image = sfSymbol("bell")
        ringItem.target = self
        toolsSub.addItem(ringItem)

        let wakeItem = NSMenuItem(title: tr("Đánh thức màn hình điện thoại", "Wake Phone Screen"), action: #selector(menuWakePhoneClicked), keyEquivalent: "")
        wakeItem.image = sfSymbol("sun.max")
        wakeItem.target = self
        toolsSub.addItem(wakeItem)

        let proxItem = NSMenuItem(title: tr("Tự động khóa Mac khi đi xa", "Auto-Lock Mac When Away"), action: #selector(menuToggleProximityLockClicked), keyEquivalent: "")
        proxItem.image = sfSymbol("lock.fill")
        proxItem.target = self
        toolsSub.addItem(proxItem)
        self.menuProximityLockItem = proxItem

        toolsParent.submenu = toolsSub
        menu.addItem(toolsParent)

        // Preferences Submenu (DeX Resolution defaulting to Auto + Language)
        let prefsParent = NSMenuItem(title: tr("Tùy chọn", "Preferences"), action: nil, keyEquivalent: "")
        prefsParent.image = sfSymbol("slider.horizontal.3")
        let prefsSub = NSMenu(title: "Preferences")

        let resBadge = (curRes == "auto") ? tr("Tự động • \(resSpec.shortLabel)", "Auto • \(resSpec.shortLabel)") : resSpec.shortLabel
        let resParent = NSMenuItem(title: tr("Độ phân giải DeX (\(resBadge))", "DeX Resolution (\(resBadge))"), action: nil, keyEquivalent: "")
        resParent.image = sfSymbol("aspectratio")
        let resSub = NSMenu(title: "DeX Resolution")

        let itemResAuto = NSMenuItem(title: tr("Tự động theo màn hình Mac (\(resSpec.shortLabel))", "Automatic for Display (\(resSpec.shortLabel))"), action: #selector(menuSetResAutoClicked), keyEquivalent: "")
        itemResAuto.target = self
        itemResAuto.state = (curRes == "auto") ? .on : .off
        resSub.addItem(itemResAuto)
        resSub.addItem(NSMenuItem.separator())

        let item1080 = NSMenuItem(title: "1080p Full HD (1920×1080 • 60fps)", action: #selector(menuSetRes1080Clicked), keyEquivalent: "")
        item1080.target = self
        item1080.state = (curRes == "1080p") ? .on : .off
        resSub.addItem(item1080)

        let item1440 = NSMenuItem(title: "1440p QHD (2560×1440 • 60fps)", action: #selector(menuSetRes1440Clicked), keyEquivalent: "")
        item1440.target = self
        item1440.state = (curRes == "1440p") ? .on : .off
        resSub.addItem(item1440)

        let item4K = NSMenuItem(title: "4K UHD (3840×2160 • 30fps)", action: #selector(menuSetRes4KClicked), keyEquivalent: "")
        item4K.target = self
        item4K.state = (curRes == "4k") ? .on : .off
        resSub.addItem(item4K)

        resParent.submenu = resSub
        prefsSub.addItem(resParent)

        let langParent = NSMenuItem(title: tr("Ngôn ngữ (Language)", "Language"), action: nil, keyEquivalent: "")
        langParent.image = sfSymbol("globe")
        let langSub = NSMenu(title: "Language")
        let pref = languagePreference
        let itemAuto = NSMenuItem(title: tr("Tự động (Auto)", "System Default"), action: #selector(menuSetLangAuto), keyEquivalent: "")
        itemAuto.target = self
        itemAuto.state = (pref == "auto") ? .on : .off
        langSub.addItem(itemAuto)

        let itemEn = NSMenuItem(title: "English", action: #selector(menuSetLangEn), keyEquivalent: "")
        itemEn.target = self
        itemEn.state = (pref == "en") ? .on : .off
        langSub.addItem(itemEn)

        let itemVi = NSMenuItem(title: "Tiếng Việt", action: #selector(menuSetLangVi), keyEquivalent: "")
        itemVi.target = self
        itemVi.state = (pref == "vi") ? .on : .off
        langSub.addItem(itemVi)

        langParent.submenu = langSub
        prefsSub.addItem(langParent)

        prefsSub.addItem(NSMenuItem.separator())

        let openLogsItem = NSMenuItem(title: tr("Mở nhật ký thao tác (Mac Logs)", "Open Action Logs (Mac)"), action: #selector(menuOpenLogsClicked), keyEquivalent: "")
        openLogsItem.image = sfSymbol("doc.text")
        openLogsItem.target = self
        prefsSub.addItem(openLogsItem)

        let pullPhoneLogsItem = NSMenuItem(title: tr("Xuất nhật ký điện thoại (Phone Logs)", "Pull Phone Logs"), action: #selector(menuPullPhoneLogsClicked), keyEquivalent: "")
        pullPhoneLogsItem.image = sfSymbol("iphone.and.arrow.forward")
        pullPhoneLogsItem.target = self
        prefsSub.addItem(pullPhoneLogsItem)

        prefsParent.submenu = prefsSub
        menu.addItem(prefsParent)

        menu.addItem(NSMenuItem.separator())

        let quitItem = NSMenuItem(title: tr("Thoát Samport", "Quit Samport"), action: #selector(menuQuitClicked), keyEquivalent: "q")
        quitItem.target = self
        menu.addItem(quitItem)

        item.menu = menu
        updateMenuBarUI()
    }

    @objc func menuSetResAutoClicked() { applyDeXResolution("auto") }
    @objc func menuSetRes1080Clicked() { applyDeXResolution("1080p") }
    @objc func menuSetRes1440Clicked() { applyDeXResolution("1440p") }
    @objc func menuSetRes4KClicked() { applyDeXResolution("4k") }

    @objc func menuSetLangAuto() { applyLanguagePreference("auto") }
    @objc func menuSetLangEn() { applyLanguagePreference("en") }
    @objc func menuSetLangVi() { applyLanguagePreference("vi") }

    private func applyLanguagePreference(_ pref: String) {
        languagePreference = pref
        rebuildMenuBarMenu()
        updateToggleUI()
        setupNativeNotifications()
    }

    func updateMenuBarUI() {
        DispatchQueue.main.async { [weak self] in
            guard let self = self else { return }
            let dev = self.phoneDeviceName
            let modeName = (self.phonePreferredMode == 0) ? "Mirror" : "DeX"
            if self.phoneBatteryPercent >= 0 {
                let symName = self.phoneIsCharging ? "bolt.fill" : "iphone"
                self.statusItem?.button?.image = self.sfSymbol(symName)
                self.statusItem?.button?.title = " \(self.phoneBatteryPercent)%"
                let chargeText = self.phoneIsCharging ? self.tr(" (Đang sạc)", " (Charging)") : ""
                let readyBadge = self.phoneRemoteReady ? self.tr(" • Sẵn sàng (\(modeName))", " • Ready (\(modeName))") : ""
                let dndBadge = self.phoneDndActive ? " • DND" : ""
                let battWord = self.tr("Pin", "Battery")
                self.menuHeaderItem?.title = "\(dev) • \(battWord) \(self.phoneBatteryPercent)%\(chargeText)\(readyBadge)\(dndBadge)"
            } else {
                self.statusItem?.button?.image = self.sfSymbol("iphone")
                self.statusItem?.button?.title = " Samport"
                self.menuHeaderItem?.title = self.tr("\(dev) • Chưa kết nối", "\(dev) • Disconnected")
            }

            if !self.phoneMediaTitle.isEmpty {
                let artistSuffix = self.phoneMediaArtist.isEmpty ? "" : " — \(self.phoneMediaArtist)"
                self.menuNowPlayingItem?.title = "\(self.phoneMediaTitle)\(artistSuffix)"
            } else {
                self.menuNowPlayingItem?.title = self.tr("Điều khiển Nhạc trên \(dev)", "Media Controls (\(dev))")
            }

            if self.isWaitingForMirrorAuth {
                self.menuConnectItem?.title = self.tr("Hủy xác thực trên điện thoại", "Cancel Phone Authentication")
                self.menuConnectItem?.state = .mixed
            } else if let s = self.wfdSession {
                let activeMode = (s.wfdMode == 0) ? "Mirror" : "DeX"
                self.menuConnectItem?.title = self.tr("Ngắt kết nối (\(activeMode))", "Disconnect (\(activeMode))")
                self.menuConnectItem?.state = .on
            } else if self.phoneRemoteReady {
                self.menuConnectItem?.title = self.tr("Kết nối (\(modeName))", "Connect (\(modeName))")
                self.menuConnectItem?.state = .off
            } else {
                self.menuConnectItem?.title = self.tr("Kết nối", "Connect")
                self.menuConnectItem?.state = .off
            }
            self.menuHotspotItem?.state = self.phoneHotspotActive ? .on : .off
            self.menuDndItem?.state = self.phoneDndActive ? .on : .off
            self.menuProximityLockItem?.state = self.proximityAutoLockEnabled ? .on : .off
        }
    }

    @objc func menuShowControlPanelClicked() {
        window?.makeKeyAndOrderFront(nil)
        NSApp.activate(ignoringOtherApps: true)
    }

    @objc func menuToggleConnectClicked() {
        toggleDeXClicked()
    }

    @objc func menuOpenLogsClicked() {
        SamportLogger.shared.log("LOGS", "User opened Mac action log file")
        let url = SamportLogger.shared.logFileURL
        if !FileManager.default.fileExists(atPath: url.path) {
            SamportLogger.shared.log("LOGS", "Initialized log file")
        }
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.1) {
            NSWorkspace.shared.open(url)
        }
    }

    @objc func menuPullPhoneLogsClicked() {
        SamportLogger.shared.log("LOGS", "User requested phone action logs (GLOG)")
        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            guard let self = self else { return }
            var pulled: Data? = nil
            for host in self.daemonTargetHosts() {
                let fd = connectDaemonSocket(host: host, timeoutSec: 3)
                if fd >= 0 {
                    defer { close(fd) }
                    var tv = timeval(tv_sec: 4, tv_usec: 0)
                    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, socklen_t(MemoryLayout<timeval>.size))
                    guard sendAll(fd: fd, bytes: Array("GLOG".utf8)) else { continue }
                    guard let magic = recvExact(fd: fd, count: 4, isRunning: { true }),
                          String(bytes: magic, encoding: .utf8) == "OKLG" else { continue }
                    guard let lenBytes = recvExact(fd: fd, count: 4, isRunning: { true }) else { continue }
                    let length = (Int(lenBytes[0]) << 24) | (Int(lenBytes[1]) << 16) | (Int(lenBytes[2]) << 8) | Int(lenBytes[3])
                    if length > 0 && length <= 2 * 1024 * 1024,
                       let body = recvExact(fd: fd, count: length, isRunning: { true }) {
                        pulled = Data(body)
                        break
                    } else if length == 0 {
                        pulled = Data()
                        break
                    }
                }
            }
            DispatchQueue.main.async {
                if let data = pulled {
                    let dir = SamportLogger.shared.logDirectoryURL
                    try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
                    let outURL = SamportLogger.shared.phoneLogFileURL
                    try? data.write(to: outURL, options: .atomic)
                    SamportLogger.shared.log("LOGS", "Pulled phone log (\(data.count) bytes) -> \(outURL.path)")
                    NSWorkspace.shared.open(outURL)
                } else {
                    self.showFloatingToastBanner(
                        title: self.tr("Không thể tải nhật ký điện thoại", "Failed to Pull Phone Logs"),
                        subtitle: self.tr("Kiểm tra kết nối USB hoặc Wi-Fi với điện thoại", "Check USB or Wi-Fi connection to phone"),
                        body: "",
                        isOTP: false
                    )
                }
            }
        }
    }

    @objc func menuMediaPlayPauseClicked() {
        DispatchQueue.global(qos: .userInteractive).async { [weak self] in
            _ = self?.sendDaemonCommandSync("MEDIA_CTRL:PLAY_PAUSE")
            self?.pollContinuityState()
        }
    }

    @objc func menuMediaNextClicked() {
        DispatchQueue.global(qos: .userInteractive).async { [weak self] in
            _ = self?.sendDaemonCommandSync("MEDIA_CTRL:NEXT")
            self?.pollContinuityState()
        }
    }

    @objc func menuMediaPrevClicked() {
        DispatchQueue.global(qos: .userInteractive).async { [weak self] in
            _ = self?.sendDaemonCommandSync("MEDIA_CTRL:PREV")
            self?.pollContinuityState()
        }
    }

    @objc func menuCaptureScreenshotClicked() {
        capturePhoneScreenshotToClipboard()
    }

    @objc func menuPullLatestImageClicked() {
        pullLatestPhoneImageToClipboard()
    }

    @objc func menuSendClipboardImageClicked() {
        guard let pngData = extractPasteboardImagePNGData() else {
            showFloatingToastBanner(
                title: tr("Clipboard Mac chưa có ảnh", "No Image in Mac Clipboard"),
                subtitle: tr("Hãy copy một ảnh (⌘C) trên Mac trước", "Copy an image on Mac first"),
                body: "",
                isOTP: false
            )
            return
        }
        pasteImageToPhone(pngData: pngData)
    }

    @objc func menuHandoffUrlToPhoneClicked() {
        handoffMacUrlToPhone()
    }

    @objc func menuPullBrowserUrlFromPhoneClicked() {
        pullBrowserUrlFromPhone()
    }

    @objc func menuToggleHotspotClicked() {
        let nextVal = phoneHotspotActive ? "0" : "1"
        DispatchQueue.global(qos: .userInteractive).async { [weak self] in
            guard let self = self else { return }
            _ = self.sendDaemonCommandSync("TOGGLE_HOTSPOT:\(nextVal)")
            self.phoneHotspotActive.toggle()
            self.updateMenuBarUI()
            let dev = self.phoneDeviceName
            DispatchQueue.main.async {
                self.showFloatingToastBanner(
                    title: self.phoneHotspotActive
                        ? self.tr("Đã bật Điểm phát sóng 5G trên \(dev)", "5G Hotspot Enabled on \(dev)")
                        : self.tr("Đã tắt Điểm phát sóng 5G trên \(dev)", "5G Hotspot Disabled on \(dev)"),
                    subtitle: "Samport Instant Hotspot",
                    body: "",
                    isOTP: false
                )
            }
        }
    }

    @objc func menuToggleDndClicked() {
        let nextVal = phoneDndActive ? "0" : "1"
        DispatchQueue.global(qos: .userInteractive).async { [weak self] in
            guard let self = self else { return }
            _ = self.sendDaemonCommandSync("SET_DND:\(nextVal)")
            self.phoneDndActive.toggle()
            self.updateMenuBarUI()
            let dev = self.phoneDeviceName
            DispatchQueue.main.async {
                self.showFloatingToastBanner(
                    title: self.phoneDndActive
                        ? self.tr("Đã bật Không làm phiền (DND) trên \(dev)", "Do Not Disturb Enabled on \(dev)")
                        : self.tr("Đã tắt Không làm phiền (DND) trên \(dev)", "Do Not Disturb Disabled on \(dev)"),
                    subtitle: "Samport Focus Sync",
                    body: "",
                    isOTP: false
                )
            }
        }
    }

    @objc func menuWakePhoneClicked() {
        SamportLogger.shared.log("POWER", "User clicked Wake Phone Screen on Mac")
        DispatchQueue.global(qos: .userInteractive).async { [weak self] in
            _ = self?.sendDaemonCommandSync("WAKE_PHONE")
        }
    }

    @objc func menuRingPhoneClicked() {
        DispatchQueue.global(qos: .userInteractive).async { [weak self] in
            guard let self = self else { return }
            let resp = self.sendDaemonCommandSync("RING_PHONE:AUTO") ?? ""
            let ringing = resp.contains("OK:RING:1") || resp.contains("RINGING")
            let dev = self.phoneDeviceName
            DispatchQueue.main.async {
                self.showFloatingToastBanner(
                    title: ringing
                        ? self.tr("Đang đổ chuông \(dev) ở âm lượng tối đa", "Ringing \(dev) at Max Volume")
                        : self.tr("Đã tắt chuông tìm điện thoại", "Stopped Ringing \(dev)"),
                    subtitle: self.tr("Nhấn lại mục này để tắt chuông sớm", "Click again to stop ringing early"),
                    body: "",
                    isOTP: false
                )
            }
        }
    }

    @objc func menuToggleProximityLockClicked() {
        proximityAutoLockEnabled.toggle()
        didTriggerProximityLock = false
        updateMenuBarUI()
        let dev = phoneDeviceName
        showFloatingToastBanner(
            title: proximityAutoLockEnabled
                ? tr("Đã bật Tự động khóa Mac khi cầm \(dev) đi xa", "Proximity Auto-Lock Enabled")
                : tr("Đã tắt Tự động khóa Mac", "Proximity Auto-Lock Disabled"),
            subtitle: proximityAutoLockEnabled
                ? tr("Mac sẽ tự khóa màn hình sau 30 giây mất kết nối với \(dev)", "Mac will lock 30s after \(dev) disconnects")
                : "",
            body: "",
            isOTP: false
        )
    }

    @objc func menuQuitClicked() {
        NSApplication.shared.terminate(nil)
    }

    // MARK: - Live Continuity Telemetry Polling & Notification / OTP / Call / URL Handoff

    func pollContinuityState() {
        DispatchQueue.global(qos: .utility).async { [weak self] in
            guard let self = self else { return }
            if self.wfdSession == nil, let usbSerial = self.detectPhysicalUSBCableSerial() {
                if self.activeSerial != usbSerial {
                    self.activeSerial = usbSerial
                }
                if self.usbForwardedSerial != usbSerial {
                    _ = self.runADB(["forward", "tcp:7240", "tcp:7240"])
                    self.usbForwardedSerial = usbSerial
                }
            }

            let now = ProcessInfo.processInfo.systemUptime
            let rawResp = self.sendDaemonCommandSync("GET_CONTINUITY_STATE")
            if rawResp == "ERR:UNKNOWN_CMD", let serial = self.activeSerial, !serial.isEmpty {
                // Auto-upgrade legacy daemon & APK to Continuity Suite v1.2.0
                self.provisionPhoneAppAndDaemon(launchOnPhone: false)
                return
            }
            guard let resp = rawResp,
                  resp.hasPrefix("STATE:") else {
                // Phone not reachable in this tick
                if self.lastPhoneSeenTimestamp > 0 && (now - self.lastPhoneSeenTimestamp) > 10.0 {
                    self.phoneBatteryPercent = -1
                    self.updateMenuBarUI()
                }
                if self.proximityAutoLockEnabled && self.hasEverConnectedPhone &&
                    !self.didTriggerProximityLock && self.lastPhoneSeenTimestamp > 0 &&
                    (now - self.lastPhoneSeenTimestamp) > 30.0 {
                    self.didTriggerProximityLock = true
                    self.lockMacScreenNow()
                }
                return
            }

            self.lastPhoneSeenTimestamp = now
            self.hasEverConnectedPhone = true
            self.didTriggerProximityLock = false

            // Format: STATE:<battery>:<charging>:<dnd>:<hotspot>:<callState>:<b64Caller>:<b64Title>:<b64Artist>:<b64PendingNotif>:<b64HandoffUrl>
            let body = String(resp.dropFirst("STATE:".count))
            let parts = body.components(separatedBy: ":")
            guard parts.count >= 8 else { return }

            let batt = Int(parts[0]) ?? -1
            let charging = (parts[1] == "1")
            let dnd = (parts[2] == "1")
            let hotspot = (parts[3] == "1")
            let callSt = Int(parts[4]) ?? 0
            let caller = self.decodeBase64UTF8(parts[5])
            let mTitle = self.decodeBase64UTF8(parts[6])
            let mArtist = self.decodeBase64UTF8(parts[7])
            let pendingNotifB64 = (parts.count >= 10) ? parts[9] : ""
            let pendingHandoffB64 = (parts.count >= 11) ? parts[10] : ""
            let devNameDecoded = (parts.count >= 12) ? self.decodeBase64UTF8(parts[11]).trimmingCharacters(in: .whitespacesAndNewlines) : ""
            let foldableFlag = (parts.count >= 13) ? (parts[12] == "1") : self.phoneIsFoldable
            let readyFlag = (parts.count >= 14) ? (parts[13] == "1") : self.phoneRemoteReady
            let prefModeVal = (parts.count >= 15) ? ((parts[14] == "0") ? 0 : 2) : self.phonePreferredMode

            var profileChanged = false
            if !devNameDecoded.isEmpty && devNameDecoded != self.phoneDeviceName {
                self.phoneDeviceName = devNameDecoded
                profileChanged = true
            }
            if parts.count >= 13 && foldableFlag != self.phoneIsFoldable {
                self.phoneIsFoldable = foldableFlag
                profileChanged = true
            }
            let readyOrModeChanged = (readyFlag != self.phoneRemoteReady || prefModeVal != self.phonePreferredMode)
            self.phoneRemoteReady = readyFlag
            self.phonePreferredMode = prefModeVal
            if self.wfdSession == nil {
                self.selectedWfdMode = prefModeVal
            }

            self.phoneBatteryPercent = batt
            self.phoneIsCharging = charging
            self.phoneDndActive = dnd
            self.phoneHotspotActive = hotspot
            self.phoneMediaTitle = mTitle
            self.phoneMediaArtist = mArtist
            if profileChanged {
                DispatchQueue.main.async {
                    self.rebuildMenuBarMenu()
                    self.updateToggleUI()
                    self.setupNativeNotifications()
                }
            } else if readyOrModeChanged {
                self.updateToggleUI()
            } else {
                self.updateMenuBarUI()
            }

            DispatchQueue.main.async {
                if !pendingNotifB64.isEmpty {
                    let notifPayload = self.decodeBase64UTF8(pendingNotifB64)
                    if !notifPayload.isEmpty {
                        self.processIncomingPhoneNotification(payload: notifPayload)
                    }
                }
                if !pendingHandoffB64.isEmpty {
                    self.processIncomingHandoffUrl(b64Url: pendingHandoffB64)
                }

                let prevCall = self.lastPresentedCallState
                self.phoneCallState = callSt
                self.phoneCallerNumber = caller
                self.lastPresentedCallState = callSt
                if callSt == 1 && prevCall != 1 {
                    self.presentIncomingCallAlert(caller: caller)
                }
            }
        }
    }

    private func decodeBase64UTF8(_ b64: String) -> String {
        guard !b64.isEmpty, let data = Data(base64Encoded: b64) else { return "" }
        return String(data: data, encoding: .utf8) ?? ""
    }

    private func fetchPhoneAppIconPNGSync(pkg: String) -> Data? {
        guard !pkg.isEmpty else { return nil }
        if let cached = appIconPNGCache[pkg] { return cached }
        let pkgBytes = Array(pkg.utf8)
        for host in daemonTargetHosts() {
            let fd = connectDaemonSocket(host: host, timeoutSec: 1)
            if fd >= 0 {
                defer { close(fd) }
                var tv = timeval(tv_sec: 0, tv_usec: 350_000)
                setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, socklen_t(MemoryLayout<timeval>.size))
                var hdr = [UInt8]()
                hdr.append(contentsOf: Array("GICO".utf8))
                var pkgLenBE = UInt32(pkgBytes.count).bigEndian
                withUnsafeBytes(of: &pkgLenBE) { hdr.append(contentsOf: $0) }
                hdr.append(contentsOf: pkgBytes)
                guard sendAll(fd: fd, bytes: hdr) else { continue }
                guard let statusBytes = recvExact(fd: fd, count: 4, isRunning: { true }),
                      String(bytes: statusBytes, encoding: .utf8) == "OKIM" else { continue }
                guard let lenBytes = recvExact(fd: fd, count: 4, isRunning: { true }) else { continue }
                let length = (Int(lenBytes[0]) << 24) | (Int(lenBytes[1]) << 16) | (Int(lenBytes[2]) << 8) | Int(lenBytes[3])
                guard length > 32 && length <= 512 * 1024 else { continue }
                guard let pngBytes = recvExact(fd: fd, count: length, isRunning: { true }) else { continue }
                return Data(pngBytes)
            }
        }
        return nil
    }

    private func processIncomingPhoneNotification(payload: String) {
        let parts = payload.components(separatedBy: ":")
        guard parts.count >= 3 else { return }
        let appLabel = decodeBase64UTF8(parts[0]).trimmingCharacters(in: .whitespacesAndNewlines)
        let title = decodeBase64UTF8(parts[1]).trimmingCharacters(in: .whitespacesAndNewlines)
        let text = decodeBase64UTF8(parts[2]).trimmingCharacters(in: .whitespacesAndNewlines)
        let pkg = (parts.count >= 5) ? decodeBase64UTF8(parts[4]).trimmingCharacters(in: .whitespacesAndNewlines) : ""

        let now = ProcessInfo.processInfo.systemUptime
        let dedupKey = "\(pkg)|\(appLabel)|\(title)|\(text)"
        if let prev = recentNotificationTimestamps[dedupKey], (now - prev) < 8.0 {
            return
        }
        recentNotificationTimestamps[dedupKey] = now
        if recentNotificationTimestamps.count > 48 {
            recentNotificationTimestamps = recentNotificationTimestamps.filter { (now - $0.value) < 15.0 }
        }

        // Exact iPhone Mirroring content structure inside macOS native Notification Center:
        // Title: Sender / Notification title
        // Subtitle: App Name • từ <DeviceName>
        // Body: Actual message text
        let dev = phoneDeviceName
        let displayTitle = !title.isEmpty ? title : (appLabel.isEmpty ? dev : appLabel)
        let sourceTag = tr("từ \(dev)", "from \(dev)")
        let displaySubtitle: String
        if !appLabel.isEmpty && appLabel.caseInsensitiveCompare(displayTitle) != .orderedSame {
            displaySubtitle = "\(appLabel) • \(sourceTag)"
        } else {
            displaySubtitle = sourceTag
        }

        let presentBanner: (Data?) -> Void = { [weak self] pngData in
            guard let self = self else { return }
            self.showFloatingToastBanner(
                title: displayTitle,
                subtitle: displaySubtitle,
                body: text,
                isOTP: false,
                appIconPNG: pngData,
                showPhoneBadge: true,
                packageName: pkg
            )
        }

        if !pkg.isEmpty {
            if let cached = appIconPNGCache[pkg] {
                presentBanner(cached)
            } else {
                DispatchQueue.global(qos: .userInitiated).async { [weak self] in
                    let fetched = self?.fetchPhoneAppIconPNGSync(pkg: pkg)
                    DispatchQueue.main.async {
                        if let data = fetched {
                            self?.appIconPNGCache[pkg] = data
                        }
                        presentBanner(fetched)
                    }
                }
            }
        } else {
            presentBanner(nil)
        }
    }

    private func processIncomingHandoffUrl(b64Url: String) {
        let urlStr = decodeBase64UTF8(b64Url).trimmingCharacters(in: .whitespacesAndNewlines)
        guard !urlStr.isEmpty else { return }
        let now = ProcessInfo.processInfo.systemUptime
        if urlStr == lastHandoffUrl && (now - lastHandoffTimestamp) < 4.0 {
            return
        }
        lastHandoffUrl = urlStr
        lastHandoffTimestamp = now

        guard let url = URL(string: urlStr) else { return }
        NSWorkspace.shared.open(url)
        showFloatingToastBanner(
            title: tr("Đã mở liên kết", "Opened Link"),
            subtitle: tr("từ \(phoneDeviceName)", "from \(phoneDeviceName)"),
            body: urlStr,
            isOTP: false,
            showPhoneBadge: true
        )
    }

    private func presentIncomingCallAlert(caller: String) {
        let displayCaller = caller.isEmpty ? tr("Số đang gọi đến", "Incoming Caller") : caller
        let alert = NSAlert()
        alert.alertStyle = .informational
        alert.messageText = tr("Cuộc gọi đến trên \(phoneDeviceName)", "Incoming Call on \(phoneDeviceName)")
        alert.informativeText = tr("Người gọi: \(displayCaller)\nBạn muốn xử lý cuộc gọi này như thế nào?", "Caller: \(displayCaller)\nHow would you like to handle this call?")
        alert.icon = appLogoImage()
        alert.addButton(withTitle: tr("Nghe máy (Loa ngoài)", "Answer (Speakerphone)"))
        alert.addButton(withTitle: tr("Từ chối cuộc gọi", "Reject Call"))
        alert.addButton(withTitle: tr("Từ chối & Nhắn SMS bận", "Reject & Send Busy SMS"))
        alert.addButton(withTitle: tr("Đóng", "Dismiss"))

        NSApp.activate(ignoringOtherApps: true)
        let response = alert.runModal()
        switch response {
        case .alertFirstButtonReturn:
            DispatchQueue.global(qos: .userInteractive).async { [weak self] in
                _ = self?.sendDaemonCommandSync("CALL_ACTION:ANSWER_SPEAKER")
            }
        case .alertSecondButtonReturn:
            DispatchQueue.global(qos: .userInteractive).async { [weak self] in
                _ = self?.sendDaemonCommandSync("CALL_ACTION:REJECT")
            }
        case .alertThirdButtonReturn:
            DispatchQueue.global(qos: .userInteractive).async { [weak self] in
                _ = self?.sendDaemonCommandSync("CALL_ACTION:REJECT_SMS")
            }
        default:
            break
        }
    }

    // MARK: - 1-Click Native Lossless Screenshot & 2-Way Image Clipboard (TCP :7240 Binary "SCRN", "GIMG", "PIMG")

    private func requestPhoneBinaryImage(magic4: String) -> Data? {
        for host in daemonTargetHosts() {
            let fd = connectDaemonSocket(host: host, timeoutSec: 4)
            if fd >= 0 {
                defer { close(fd) }
                var tv = timeval(tv_sec: 5, tv_usec: 0)
                setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, socklen_t(MemoryLayout<timeval>.size))
                guard sendAll(fd: fd, bytes: Array(magic4.utf8)) else { continue }
                guard let statusBytes = recvExact(fd: fd, count: 4, isRunning: { true }),
                      String(bytes: statusBytes, encoding: .utf8) == "OKIM" else { continue }
                guard let lenBytes = recvExact(fd: fd, count: 4, isRunning: { true }) else { continue }
                let length = (Int(lenBytes[0]) << 24) | (Int(lenBytes[1]) << 16) | (Int(lenBytes[2]) << 8) | Int(lenBytes[3])
                guard length > 64 && length <= 35 * 1024 * 1024 else { continue }
                guard let imgBytes = recvExact(fd: fd, count: length, isRunning: { true }) else { continue }
                return Data(imgBytes)
            }
        }
        return nil
    }

    func capturePhoneScreenshotToClipboard() {
        let dev = phoneDeviceName
        statusLabel?.stringValue = tr("Đang chụp màn hình \(dev)...", "Capturing \(dev) screenshot...")
        DispatchQueue.global(qos: .userInteractive).async { [weak self] in
            guard let self = self else { return }
            guard let pngData = self.requestPhoneBinaryImage(magic4: "SCRN"),
                  let img = NSImage(data: pngData) else {
                DispatchQueue.main.async {
                    self.showFloatingToastBanner(
                        title: self.tr("Không thể chụp màn hình \(dev)", "Failed to Capture \(dev) Screenshot"),
                        subtitle: self.tr("Hãy kiểm tra kết nối với điện thoại", "Check phone connection"),
                        body: "",
                        isOTP: false
                    )
                    self.updateToggleUI()
                }
                return
            }
            DispatchQueue.main.async {
                let pb = NSPasteboard.general
                pb.clearContents()
                pb.setData(pngData, forType: .png)
                pb.writeObjects([img])
                self.statusLabel?.stringValue = self.tr("Đã copy ảnh chụp màn hình \(dev)", "\(dev) screenshot copied")
                self.statusLabel?.textColor = .systemGreen
                self.showFloatingToastBanner(
                    title: self.tr("Đã chụp màn hình \(dev) vào Clipboard", "\(dev) Screenshot Copied to Clipboard"),
                    subtitle: self.tr("Nhấn ⌘V để dán ngay vào ứng dụng trên Mac", "Press ⌘V to paste into any Mac app"),
                    body: "",
                    isOTP: true
                )
            }
        }
    }

    func pullLatestPhoneImageToClipboard() {
        let dev = phoneDeviceName
        statusLabel?.stringValue = tr("Đang lấy ảnh mới nhất từ \(dev)...", "Pulling latest image from \(dev)...")
        DispatchQueue.global(qos: .userInteractive).async { [weak self] in
            guard let self = self else { return }
            guard let imgData = self.requestPhoneBinaryImage(magic4: "GIMG"),
                  let img = NSImage(data: imgData) else {
                DispatchQueue.main.async {
                    self.showFloatingToastBanner(
                        title: self.tr("Không tìm thấy ảnh mới trên \(dev)", "No Recent Image Found on \(dev)"),
                        subtitle: "",
                        body: "",
                        isOTP: false
                    )
                    self.updateToggleUI()
                }
                return
            }
            DispatchQueue.main.async {
                let pb = NSPasteboard.general
                pb.clearContents()
                pb.writeObjects([img])
                self.statusLabel?.stringValue = self.tr("Đã copy ảnh từ \(dev) vào Clipboard", "Photo from \(dev) copied to Clipboard")
                self.statusLabel?.textColor = .systemGreen
                self.showFloatingToastBanner(
                    title: self.tr("Đã lấy ảnh mới nhất từ \(dev) vào Clipboard", "Latest Photo from \(dev) Copied to Clipboard"),
                    subtitle: self.tr("Nhấn ⌘V để dán ngay vào ứng dụng trên Mac", "Press ⌘V to paste into any Mac app"),
                    body: "",
                    isOTP: true
                )
            }
        }
    }

    private func extractPasteboardImagePNGData() -> Data? {
        let pb = NSPasteboard.general
        if let png = pb.data(forType: .png), !png.isEmpty {
            return png
        }
        if let tiff = pb.data(forType: .tiff),
           let rep = NSBitmapImageRep(data: tiff),
           let png = rep.representation(using: .png, properties: [:]) {
            return png
        }
        if let imgs = pb.readObjects(forClasses: [NSImage.self], options: nil) as? [NSImage],
           let first = imgs.first,
           let tiff = first.tiffRepresentation,
           let rep = NSBitmapImageRep(data: tiff),
           let png = rep.representation(using: .png, properties: [:]) {
            return png
        }
        return nil
    }

    func pasteImageToPhone(pngData: Data) {
        let dev = phoneDeviceName
        statusLabel?.stringValue = tr("Đang gửi ảnh sang \(dev)...", "Sending image to \(dev)...")
        DispatchQueue.global(qos: .userInteractive).async { [weak self] in
            guard let self = self else { return }
            var success = false
            for host in self.daemonTargetHosts() {
                let fd = connectDaemonSocket(host: host, timeoutSec: 4)
                if fd >= 0 {
                    defer { close(fd) }
                    var hdr = [UInt8]()
                    hdr.append(contentsOf: Array("PIMG".utf8))
                    var lenBE = UInt32(pngData.count).bigEndian
                    withUnsafeBytes(of: &lenBE) { hdr.append(contentsOf: $0) }
                    guard sendAll(fd: fd, bytes: hdr),
                          sendAll(fd: fd, bytes: Array(pngData)) else { continue }
                    var tv = timeval(tv_sec: 4, tv_usec: 0)
                    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, socklen_t(MemoryLayout<timeval>.size))
                    var buf = [UInt8](repeating: 0, count: 512)
                    let n = recv(fd, &buf, buf.count, 0)
                    if n > 0, let s = String(bytes: buf[0..<n], encoding: .utf8), s.hasPrefix("OK:") {
                        success = true
                        break
                    }
                }
            }
            DispatchQueue.main.async {
                if success {
                    self.statusLabel?.stringValue = self.tr("Đã gửi ảnh sang Bộ sưu tập \(dev)", "Image saved to \(dev) Gallery")
                    self.statusLabel?.textColor = .systemGreen
                    self.showFloatingToastBanner(
                        title: self.tr("Đã gửi ảnh từ Clipboard Mac sang \(dev)", "Sent Mac Clipboard Image to \(dev)"),
                        subtitle: self.tr("Đã lưu vào Bộ sưu tập (Pictures/Samport) & Download", "Saved to Gallery (Pictures/Samport) & Download"),
                        body: "",
                        isOTP: false
                    )
                } else {
                    self.updateToggleUI()
                }
            }
        }
    }

    // MARK: - 2-Way Browser & Link Handoff (Safari / Chrome <-> Samsung Galaxy)

    private func detectActiveMacBrowserOrClipboardURL() -> String? {
        // 1. Check if Clipboard already holds an http(s) URL
        if let clip = NSPasteboard.general.string(forType: .string)?.trimmingCharacters(in: .whitespacesAndNewlines),
           (clip.hasPrefix("https://") || clip.hasPrefix("http://")),
           !clip.contains(" ") && !clip.contains("\n") {
            return clip
        }
        // 2. Query Safari or Google Chrome via AppleScript
        let scripts = [
            "tell application \"System Events\" to if exists (processes where name is \"Safari\") then tell application \"Safari\" to if (count of windows) > 0 then return URL of current tab of front window",
            "tell application \"System Events\" to if exists (processes where name is \"Google Chrome\") then tell application \"Google Chrome\" to if (count of windows) > 0 then return URL of active tab of front window"
        ]
        for sc in scripts {
            let proc = Process()
            proc.executableURL = URL(fileURLWithPath: "/usr/bin/osascript")
            proc.arguments = ["-e", sc]
            let pipe = Pipe()
            proc.standardOutput = pipe
            proc.standardError = pipe
            do {
                try proc.run()
                proc.waitUntilExit()
                let out = String(data: pipe.fileHandleForReading.readDataToEndOfFile(), encoding: .utf8)?
                    .trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
                if out.hasPrefix("https://") || out.hasPrefix("http://") {
                    return out
                }
            } catch {}
        }
        return nil
    }

    func handoffMacUrlToPhone() {
        let dev = phoneDeviceName
        DispatchQueue.global(qos: .userInteractive).async { [weak self] in
            guard let self = self else { return }
            guard let urlStr = self.detectActiveMacBrowserOrClipboardURL() else {
                DispatchQueue.main.async {
                    self.showFloatingToastBanner(
                        title: self.tr("Không tìm thấy URL để gửi sang \(dev)", "No Active URL Found"),
                        subtitle: self.tr("Hãy mở một trang trên Safari / Chrome hoặc copy link vào Clipboard", "Open a page in Safari/Chrome or copy a link first"),
                        body: "",
                        isOTP: false
                    )
                }
                return
            }
            let b64 = urlStr.data(using: .utf8)?.base64EncodedString() ?? ""
            let resp = self.sendDaemonCommandSync("OPEN_URL:\(b64)") ?? ""
            DispatchQueue.main.async {
                if resp.hasPrefix("OK:") {
                    self.showFloatingToastBanner(
                        title: self.tr("Đã mở trang web trên \(dev)", "Opened Web Page on \(dev)"),
                        subtitle: urlStr,
                        body: "",
                        isOTP: false
                    )
                }
            }
        }
    }

    func pullBrowserUrlFromPhone() {
        let dev = phoneDeviceName
        DispatchQueue.global(qos: .userInteractive).async { [weak self] in
            guard let self = self else { return }
            guard let resp = self.sendDaemonCommandSync("GET_BROWSER_URL"),
                  resp.hasPrefix("BROWSER_URL:") else { return }
            let b64 = String(resp.dropFirst("BROWSER_URL:".count))
            let urlStr = self.decodeBase64UTF8(b64).trimmingCharacters(in: .whitespacesAndNewlines)
            DispatchQueue.main.async {
                if !urlStr.isEmpty, let url = URL(string: urlStr) {
                    NSWorkspace.shared.open(url)
                    self.showFloatingToastBanner(
                        title: self.tr("Đã mở trang web từ \(dev) lên Mac", "Opened Web Page from \(dev) on Mac"),
                        subtitle: urlStr,
                        body: "",
                        isOTP: false
                    )
                } else {
                    self.showFloatingToastBanner(
                        title: self.tr("Không tìm thấy trang web đang mở trên \(dev)", "No Active Web Page Found on \(dev)"),
                        subtitle: self.tr("Mẹo: Bạn cũng có thể bấm Chia sẻ -> 'Open on Mac / PC (Samport)' trên điện thoại", "Tip: You can also use Share -> 'Open on Mac / PC (Samport)' on your phone"),
                        body: "",
                        isOTP: false
                    )
                }
            }
        }
    }

    private func lockMacScreenNow() {
        let proc = Process()
        proc.executableURL = URL(fileURLWithPath: "/usr/bin/pmset")
        proc.arguments = ["displaysleepnow"]
        try? proc.run()
    }

    // MARK: - Native macOS Notification Center (UNUserNotificationCenter) — Single Unified System Notification

    func setupNativeNotifications() {
        let center = UNUserNotificationCenter.current()
        center.delegate = self

        let openAction = UNNotificationAction(
            identifier: "OPEN_ON_FOLD8",
            title: tr("Mở trên \(phoneDeviceName)", "Open on \(phoneDeviceName)"),
            options: [.foreground]
        )
        let dismissAction = UNNotificationAction(
            identifier: "DISMISS_NOTIF",
            title: tr("Đóng", "Dismiss"),
            options: [.destructive]
        )
        let category = UNNotificationCategory(
            identifier: "SAMPORT_PHONE_NOTIF",
            actions: [openAction, dismissAction],
            intentIdentifiers: [],
            options: [.customDismissAction]
        )
        center.setNotificationCategories([category])
        center.requestAuthorization(options: [.alert, .sound, .badge]) { _, _ in }
    }

    func userNotificationCenter(
        _ center: UNUserNotificationCenter,
        willPresent notification: UNNotification,
        withCompletionHandler completionHandler: @escaping (UNNotificationPresentationOptions) -> Void
    ) {
        // Show native macOS system banner + sound even while Samport is the active foreground app
        completionHandler([.banner, .list, .sound])
    }

    func userNotificationCenter(
        _ center: UNUserNotificationCenter,
        didReceive response: UNNotificationResponse,
        withCompletionHandler completionHandler: @escaping () -> Void
    ) {
        defer { completionHandler() }
        if response.actionIdentifier == "DISMISS_NOTIF" || response.actionIdentifier == UNNotificationDismissActionIdentifier {
            return
        }
        let userInfo = response.notification.request.content.userInfo
        if let pkg = userInfo["packageName"] as? String, !pkg.isEmpty {
            let b64 = pkg.data(using: .utf8)?.base64EncodedString() ?? ""
            DispatchQueue.global(qos: .userInteractive).async { [weak self] in
                _ = self?.sendDaemonCommandSync("OPEN_APP:\(b64)")
            }
            DispatchQueue.main.async { [weak self] in
                guard let self = self else { return }
                if self.wfdSession == nil {
                    self.selectedWfdMode = 0
                    self.updateToggleUI()
                    self.startDeXSession()
                } else {
                    self.dexWindow?.makeKeyAndOrderFront(nil)
                    NSApp.activate(ignoringOtherApps: true)
                }
            }
        }
    }

    private func deliverFallbackSystemNotification(title: String, subtitle: String, body: String) {
        let safeTitle = title.replacingOccurrences(of: "\"", with: "'").replacingOccurrences(of: "\\", with: "")
        let safeSub = subtitle.replacingOccurrences(of: "\"", with: "'").replacingOccurrences(of: "\\", with: "")
        let safeBody = (body.isEmpty ? subtitle : body).replacingOccurrences(of: "\"", with: "'").replacingOccurrences(of: "\\", with: "")
        DispatchQueue.global(qos: .utility).async {
            let proc = Process()
            proc.executableURL = URL(fileURLWithPath: "/usr/bin/osascript")
            let script = safeSub.isEmpty
                ? "display notification \"\(safeBody)\" with title \"\(safeTitle)\""
                : "display notification \"\(safeBody)\" with title \"\(safeTitle)\" subtitle \"\(safeSub)\""
            proc.arguments = ["-e", script]
            try? proc.run()
        }
    }

    func showFloatingToastBanner(
        title: String,
        subtitle: String,
        body: String,
        isOTP: Bool,
        appIconPNG: Data? = nil,
        showPhoneBadge: Bool = false,
        packageName: String = ""
    ) {
        let center = UNUserNotificationCenter.current()
        center.getNotificationSettings { [weak self] settings in
            guard let self = self else { return }
            if settings.authorizationStatus == .denied {
                self.deliverFallbackSystemNotification(title: title, subtitle: subtitle, body: body)
                return
            }

            let content = UNMutableNotificationContent()
            content.title = title
            content.subtitle = subtitle
            content.body = body
            content.sound = .default
            if !packageName.isEmpty {
                content.categoryIdentifier = "SAMPORT_PHONE_NOTIF"
                content.userInfo = ["packageName": packageName]
            }

            if let png = appIconPNG, png.count > 32 {
                let tmpURL = URL(fileURLWithPath: NSTemporaryDirectory())
                    .appendingPathComponent("samport_icon_\(UUID().uuidString).png")
                if (try? png.write(to: tmpURL)) != nil,
                   let att = try? UNNotificationAttachment(
                       identifier: "appIcon",
                       url: tmpURL,
                       options: [UNNotificationAttachmentOptionsTypeHintKey: "public.png"]
                   ) {
                    content.attachments = [att]
                }
            }

            let req = UNNotificationRequest(
                identifier: "samport.\(UUID().uuidString)",
                content: content,
                trigger: nil
            )
            center.add(req) { [weak self] err in
                if err != nil {
                    self?.deliverFallbackSystemNotification(title: title, subtitle: subtitle, body: body)
                }
            }
        }
    }
}

let app = NSApplication.shared
let delegate = AppDelegate()
app.delegate = delegate
app.run()
